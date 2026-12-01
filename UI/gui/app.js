const POLL_MS = 400;
const animatedOrders = new Set();
let liveMaxDurationMs = 8000;   // policy-wide fallback; an order's own deadline_ms wins
let liveEnergyBudget = 120;     // policy-wide fallback; an order's own energy_budget wins

async function fetchOrders() {
  const res = await fetch("/orders/");
  return res.json();
}

async function fetchStations() {
  const res = await fetch("/stations/");
  return res.json();
}

async function fetchBelt() {
  const res = await fetch("/belt/");
  return res.json();
}

async function fetchQueue() {
  const res = await fetch("/queue/");
  return res.json();
}

async function fetchPolicy() {
  const res = await fetch("/policy/");
  return res.json();
}

function lastLog(order) {
  const logs = order.production_logs || [];
  if (!logs.length) return null;
  return [...logs].sort((a, b) => new Date(a.timestamp) - new Date(b.timestamp)).at(-1);
}

function sortedLogs(order) {
  const logs = order.production_logs || [];
  return [...logs].sort((a, b) => new Date(a.timestamp) - new Date(b.timestamp));
}

function visitedPath(order) {
  const path = [];
  for (const l of sortedLogs(order)) {
    if (path.at(-1) !== l.station) path.push(l.station);
  }
  return path;
}

function completedStations(order) {
  const seen = new Set();
  const path = [];
  for (const l of sortedLogs(order)) {
    if (l.new_status === "COMPLETED" && !seen.has(l.station)) {
      seen.add(l.station);
      path.push(l.station);
    }
  }
  return path;
}

function partForStation(name) {
  const n = name.toLowerCase();

  if (n.includes("trunk")) return "trunks";
  if (n.includes("wheel")) return "wheels";
  if (n.includes("torque")) return "torque";
  if (n.includes("optional")) return "optional";

  return null;
}

const PART_LABELS = {
  trunks: "Trunks",
  wheels: "Wheels",
  torque: "Torque",
  optional: "Optional"
};

function friendlyStationName(name) {
  const part = partForStation(name);
  return part ? PART_LABELS[part] : name;
}

function abbr(station) {
  return friendlyStationName(station).slice(0, 2);
}

function checkWorkflow(order, stations) {
  const logs = sortedLogs(order);
  const visitOrder = visitedPath(order);
  const counts = {};
  for (const l of logs) counts[l.station] = (counts[l.station] || 0) + 1;
  for (const s of stations) if (!(s in counts)) return "bad";
  for (const s of stations) if (counts[s] > 2) return "bad";
  if (new Set(visitOrder).size !== visitOrder.length) return "bad";
  return "ok";
}

function appliedValues(order) {
  const logs = sortedLogs(order).filter(l => l.data_payload && Object.keys(l.data_payload).length > 0);
  if (logs.length === 0) return { front: null, rear: null, torque: null };
  const first = logs[0];
  const last = logs.at(-1);
  return {
    front: first.data_payload.color_applied ?? null,
    rear: logs.length > 1 ? (last.data_payload.color_applied ?? null) : null,
    torque: last.data_payload.torque_applied ?? null,
  };
}

function checkContent(order) {
  const applied = appliedValues(order);
  if (applied.front === null && applied.rear === null && applied.torque === null) return "unknown";
  if (applied.torque !== null && applied.torque !== order.torque_setting) return "bad";
  if (applied.front !== null && applied.front !== order.wheel_color_front) return "bad";
  if (applied.rear !== null && applied.rear !== order.wheel_color_rear) return "bad";
  return "ok";
}

// The deadline that counts is the order's own (what its customer asked for); the policy limit is only a fallback.
function checkDuration(order) {
  const start = new Date(order.created_at).getTime();
  const end = order.finished_at ? new Date(order.finished_at).getTime() : Date.now();
  const elapsed = Math.max(0, end - start);
  const own = typeof order.deadline_ms === "number";
  const max = own ? order.deadline_ms : liveMaxDurationMs;
  return { elapsed, max, own, violation: elapsed > max, remaining: max - elapsed, running: !order.finished_at };
}

// Energy used so far: the sum of what each completed pass consumed, against the order's own budget.
function checkEnergy(order) {
  let used = 0;
  const parts = [];
  for (const l of sortedLogs(order)) {
    const p = l.data_payload || {};
    if (l.new_status === "COMPLETED" && typeof p.energy_used === "number") {
      used += p.energy_used;
      parts.push({ label: `${friendlyStationName(l.station)} ${p.instance ?? l.instance ?? ""}`.trim(), energy: p.energy_used });
    }
  }
  const own = typeof order.energy_budget === "number";
  const budget = own ? order.energy_budget : liveEnergyBudget;
  return { used, budget, own, parts, violation: used > budget };
}

const fmtSec = ms => (ms / 1000).toFixed(1) + " s";
const fmtUnits = v => (Math.round(v * 10) / 10).toFixed(1);

function meter(value, max, bad) {
  const pct = Math.max(0, Math.min(100, max > 0 ? (100 * value) / max : 0));
  return `<span class="meter"><span class="meter-fill ${bad ? "bad" : "ok"}" style="width:${pct}%"></span></span>`;
}

// Why a check failed, in words, so the message can sit next to the data it is about.
function contentProblems(order) {
  const a = appliedValues(order);
  const out = [];
  if (a.torque !== null && a.torque !== order.torque_setting) out.push(`torque ${a.torque} instead of ${order.torque_setting}`);
  if (a.front !== null && a.front !== order.wheel_color_front) out.push(`front ${a.front} instead of ${order.wheel_color_front}`);
  if (a.rear !== null && a.rear !== order.wheel_color_rear) out.push(`rear ${a.rear} instead of ${order.wheel_color_rear}`);
  return out;
}

function workflowProblems(order, stations) {
  const logs = sortedLogs(order);
  const counts = {};
  for (const l of logs) counts[l.station] = (counts[l.station] || 0) + 1;
  const out = [];
  const missing = stations.filter(s => !(s in counts));
  if (missing.length) out.push(`not visited: ${missing.map(friendlyStationName).join(", ")}`);
  const many = stations.filter(s => counts[s] > 2);
  if (many.length) out.push(`too many log entries at: ${many.map(friendlyStationName).join(", ")}`);
  const visit = visitedPath(order);
  if (new Set(visit).size !== visit.length) out.push("a station was visited twice");
  return out;
}

function problemText(list) {
  return list.length ? `<span class="problem">${list.join("; ")}</span>` : "";
}

// A "step" is one visit to one station instance, e.g. { station: "Wheels", instance: "B" }.
function stepKey(s) { return `${s.station}|${s.instance ?? ""}`; }
function stepLabel(s) {
  const type = friendlyStationName(s.station);
  return s.instance ? `${type} ${s.instance}` : type;
}

function visitedSteps(order) {
  const steps = [];
  for (const l of sortedLogs(order)) {
    const step = { station: l.station, instance: (l.data_payload && l.data_payload.instance) ?? null };
    if (!steps.length || stepKey(steps.at(-1)) !== stepKey(step)) steps.push(step);
  }
  return steps;
}

// Where the order is right now according to the live station status:
// waiting in an instance's queue, or holding one of its tables.
function liveLocation(order, stationsInfo) {
  for (const info of (stationsInfo || [])) {
    const waiting = info.waiting_orders || [];
    if (waiting.includes(order.id)) {
      return { info, kind: "queued", position: waiting.indexOf(order.id) + 1 };
    }
    const table = (info.tables || []).find(t => t.order_id === order.id);
    if (table) {
      const kind = table.phase === "entrance" ? "enter" : table.phase === "exit" ? "exit" : "process";
      return { info, kind, table };
    }
  }
  return null;
}

function stepPhase(step, live) {
  if (live && live.info.station === step.station && live.info.instance === step.instance) return live.kind;
  return "exited";
}

function pathSteps(order, stationsInfo) {
  const steps = visitedSteps(order);
  const live = liveLocation(order, stationsInfo);
  if (live) {
    const ls = { station: live.info.station, instance: live.info.instance };
    if (!steps.length || stepKey(steps.at(-1)) !== stepKey(ls)) steps.push(ls);
  }
  return { steps, live };
}

function pathTrail(order, stationsInfo) {
  const { steps, live } = pathSteps(order, stationsInfo);
  return steps.map(s => {
    const phase = stepPhase(s, live);
    const chips = [];
    if (phase === "queued") chips.push({ k: "Queue", cls: "current" });
    chips.push({ k: "Enter", cls: phase === "enter" ? "current" : phase === "queued" ? "pending" : "done" });
    chips.push({ k: "Process", cls: phase === "process" ? "current" : (phase === "exit" || phase === "exited") ? "done" : "pending" });
    chips.push({ k: "Exit", cls: phase === "exit" ? "current" : phase === "exited" ? "done" : "pending" });
    const chipsHtml = chips.map(c => `<span class="phase-chip ${c.cls}">${c.k}</span>`).join("");
    return `<span class="chip-group"><span class="chip-station-label">${stepLabel(s)}</span>${chipsHtml}</span>`;
  }).join('<span class="arrow">→</span>');
}

function locationText(order, stationsInfo) {
  if (order.finished_at) return "Finished";
  if (order.stage === "inspection" && !order.transit) return "In <b>quality control</b>";
  if (order.transit && order.transit.to === "QualityControl") return "On the way to <b>quality control</b>";
  const { steps, live } = pathSteps(order, stationsInfo);
  if (live) {
    const label = stepLabel({ station: live.info.station, instance: live.info.instance });
    if (live.kind === "queued") return `Queued at <b>${label}</b> (position ${live.position})`;
    if (live.kind === "enter") return `Arriving at <b>${label}</b> (${live.table.table})`;
    if (live.kind === "exit") return `Leaving <b>${label}</b> (${live.table.table})`;
    return `Processing at <b>${label}</b> (${live.table.table})`;
  }
  return steps.length ? `Between stations (last: ${stepLabel(steps.at(-1))})` : "On the storage rack";
}

// function pathTrail(order) {
//   const path = visitedPath(order);
//   const lastStation = path.at(-1);
//   const isCurrentlyHere = order.station_status === "IN_PROGRESS";
//   return path.map((s, i) => {
//     const isCurrent = isCurrentlyHere && s === lastStation && i === path.length - 1;
//     return `<span class="chip ${isCurrent ? "current" : "done"}">${abbr(s)}</span>`;
//   }).join('<span class="arrow">→</span>');
// }

// --- Skateboard visual ---

const COLOR_MAP = { "White": "#e8e8e8", "Blue": "#4a90d9", "Green": "#5cb85c", "Orange": "#e8934a" };
// a colour of config/factory.conf without an entry above is drawn as the CSS colour of that name ("Red" -> red)
function wheelColor(name) {
  if (COLOR_MAP[name]) return COLOR_MAP[name];
  const css = String(name || "").toLowerCase();
  return typeof CSS !== "undefined" && CSS.supports && CSS.supports("color", css) ? css : "#ddd";
}

function deckFillFor(speedHint) {
  if (speedHint === "fast") return "#4a2f22";
  if (speedHint === "slow") return "#22304a";
  return "#3a3a3d";
}

function gripDots(opacity) {
  let dots = "";
  for (let x = 32; x <= 88; x += 10) {
    for (let y = 22; y <= 38; y += 8) {
      dots += `<circle cx="${x}" cy="${y}" r="1" fill="#222" opacity="${opacity}"/>`;
    }
  }
  return dots;
}

const PART_DEFS = {
  trunks: {
    solid: `<rect x="22" y="14" width="5" height="32" rx="2" fill="#999"/><rect x="93" y="14" width="5" height="32" rx="2" fill="#999"/>`,
    ghost: `<rect x="22" y="14" width="5" height="32" rx="2" fill="none" stroke="#555" stroke-width="1" stroke-dasharray="2,2" opacity="0.35"/><rect x="93" y="14" width="5" height="32" rx="2" fill="none" stroke="#555" stroke-width="1" stroke-dasharray="2,2" opacity="0.35"/>`,
  },
  guard: {
    solid: `<line x1="35" y1="15" x2="85" y2="15" stroke="#bbb" stroke-width="3" stroke-linecap="round"/><line x1="35" y1="45" x2="85" y2="45" stroke="#bbb" stroke-width="3" stroke-linecap="round"/>`,
    ghost: `<line x1="35" y1="15" x2="85" y2="15" stroke="#555" stroke-width="2" stroke-dasharray="2,2" opacity="0.35"/><line x1="35" y1="45" x2="85" y2="45" stroke="#555" stroke-width="2" stroke-dasharray="2,2" opacity="0.35"/>`,
  },
};

function wheelsGroup(order, has) {
  if (!has) {
    return `<circle cx="24.5" cy="12" r="4" fill="none" stroke="#555" stroke-dasharray="1,2" opacity="0.35"/><circle cx="24.5" cy="48" r="4" fill="none" stroke="#555" stroke-dasharray="1,2" opacity="0.35"/><circle cx="95.5" cy="12" r="4" fill="none" stroke="#555" stroke-dasharray="1,2" opacity="0.35"/><circle cx="95.5" cy="48" r="4" fill="none" stroke="#555" stroke-dasharray="1,2" opacity="0.35"/>`;
  }
  const applied = appliedValues(order);
  const front = wheelColor(applied.front ?? order.wheel_color_front);
  const rear = wheelColor(applied.rear ?? order.wheel_color_rear);
  return `<circle cx="24.5" cy="12" r="4" fill="${front}" stroke="#222"/><circle cx="24.5" cy="48" r="4" fill="${front}" stroke="#222"/><circle cx="95.5" cy="12" r="4" fill="${rear}" stroke="#222"/><circle cx="95.5" cy="48" r="4" fill="${rear}" stroke="#222"/>`;
}

function torqueGroup(order, has) {
  if (!has) {
    return `<circle cx="35" cy="30" r="5" fill="none" stroke="#555" stroke-dasharray="1,2" opacity="0.35"/><rect x="33" y="18" width="4" height="10" rx="1" fill="none" stroke="#555" stroke-dasharray="1,2" opacity="0.35"/>`;
  }
  const applied = appliedValues(order);
  const ok = applied.torque !== null && applied.torque === order.torque_setting;
  const color = applied.torque === null ? "#999" : (ok ? "#7ee08a" : "#ff8080");
  return `<circle cx="35" cy="30" r="5" fill="none" stroke="${color}" stroke-width="2"/><rect x="33" y="16" width="4" height="12" rx="1" fill="${color}"/>`;
}

// A skate on the storage rack before any order is written on it: grey, no number, no parts.
function blankSkateSVG() {
  const ghosts = Object.values(PART_DEFS).map(p => p.ghost).join("");
  return `<svg viewBox="0 0 120 60" class="skate-svg blank">
      <path d="M8 30 Q10 18 25 16 L95 16 Q110 18 112 30 Q110 42 95 44 L25 44 Q10 42 8 30 Z" fill="#55565b" stroke="#77787d" stroke-width="1.5"/>
      ${ghosts}
    </svg>`;
}

// A finished skate: the same white pill as an order in the queue. Its number is bright green (every norm kept) or bright red
// (a violation), with a dot in the corner in the colour of the handler that built it.
function finishedChipSVG(order) {
  const id = String(order.id), size = id.length > 2 ? 20 : 25;
  return `<svg viewBox="0 0 120 60" class="skate-svg finished-chip">
      <rect class="chip-body" x="22" y="8" width="76" height="44" rx="22" fill="#fff" stroke="#c9c9cf" stroke-width="2"/>
      <text x="60" y="31" font-size="${size}" font-weight="800" fill="${resultColor(order)}" text-anchor="middle" dominant-baseline="central">${id}</text>
      <circle class="chip-dot" cx="94" cy="10" r="8" fill="${order.handler_color || NO_HANDLER_COLOR}" stroke="#1c1c1e" stroke-width="2"/>
    </svg>`;
}

function skateboardSVG(order, speedHint) {
  //const gainedStations = visitedPath(order);
  const gainedStations = completedStations(order);
  const gainedParts = new Set(gainedStations.map(partForStation).filter(Boolean));
  const genericStations = gainedStations.filter(s => partForStation(s) === null);

  const partHtml = (part, markup) => {
    const key = `${order.id}-part-${part}`;
    const isNew = gainedParts.has(part) && !animatedOrders.has(key);
    if (isNew) animatedOrders.add(key);
    return `<g class="part ${isNew ? "part-pop" : ""}">${markup}</g>`;
  };

  const staticPartsHtml = Object.keys(PART_DEFS).map(part =>
    partHtml(part, gainedParts.has(part) ? PART_DEFS[part].solid : PART_DEFS[part].ghost)
  ).join("");

  const wheelsHtml = partHtml("wheels", wheelsGroup(order, gainedParts.has("wheels")));
  const torqueHtml = partHtml("torque", torqueGroup(order, gainedParts.has("torque")));

  const genericHtml = genericStations.map(s => {
    const key = `${order.id}-part-${s}`;
    const isNew = !animatedOrders.has(key);
    if (isNew) animatedOrders.add(key);
    return `<g class="part ${isNew ? "part-pop" : ""}">
      <circle cx="60" cy="30" r="7" fill="#333" stroke="#888" stroke-width="1"/>
      <text x="60" y="33" font-size="6" fill="#ccc" text-anchor="middle">${abbr(s)}</text>
    </g>`;
  }).join("");

  return `
    <svg viewBox="0 0 120 60" class="skate-svg">
      <path d="M8 30 Q10 18 25 16 L95 16 Q110 18 112 30 Q110 42 95 44 L25 44 Q10 42 8 30 Z" fill="${order.handler_color || deckFillFor(speedHint)}" stroke="#222" stroke-width="1.5"/>
      ${speedHint === "fast" ? `<path d="M99 24 L105 30 L99 36 M93 24 L99 30 L93 36" fill="none" stroke="#111" stroke-width="2" opacity="0.7"/>` : ""}
      ${staticPartsHtml}
      ${wheelsHtml}
      ${torqueHtml}
      ${genericHtml}
      <text x="60" y="34" font-size="18" font-weight="800" fill="#fff" text-anchor="middle" stroke="#000" stroke-width="0.8" paint-order="stroke">${order.id}</text>
    </svg>
  `;
}

function badge(status) {
  const label = { ok: "ok", bad: "incorrect", unknown: "n/a" }[status];
  return `<span class="badge ${status === "ok" ? "ok" : status === "bad" ? "bad" : "unknown"}">${label}</span>`;
}

// What quality_control decided about one norm of this order ("ok" or "violation"), written on the order's skate artifact.
// It stays invisible until quality_control has decided; it sits right next to the "OK / incorrect" badge of that attribute.
function qcBadge(order, norm) {
  const v = order.inspection && order.inspection[norm];
  if (v !== "ok" && v !== "violation") return "";
  return `<span class="badge qc ${v === "ok" ? "ok" : "bad"}" title="verdict of quality_control on norm ${norm}">${v}</span>`;
}

// --- Factory floor layout ---
// Left to right: [number of new orders] | Empty | one RECTANGLE per station type | Finished.
// A rectangle holds the boxes of the instances of that type (e.g. Wheels A and B), stacked. Skates only travel on the
// two conveyor belts: the top belt runs left to right (Empty -> stations -> Finished), the bottom belt right to left
// (back to a station further left). A belt ends at the RECTANGLE of a station type; inside the rectangle the skate then
// jumps to the specific station box (that jump is the movement the floor always had).
// Boxes are (re)built whenever the set of instances changes. Skate sprites are persistent DOM nodes keyed by order id,
// moved by the animator below. Inside a box: work row (entrance -> inside -> exit) on top, waiting queue below.

const TYPE_ORDER = ["Trunks", "Wheels", "Torque", "Optional"];
const BOX_W = 220, BOX_H = 176, BOX_GAP = 8, FLOOR_PAD = 10;
const TYPE_PAD = 10;       // space between a station-type rectangle and the instance boxes inside it
const TYPE_W = BOX_W + 2 * TYPE_PAD;
const TYPE_GAP = 32;       // space between two rectangles
const EF_W = 160;          // width of the Empty / Finished boxes
const ORDERS_W = 56;       // the queue of new orders (a vertical line of ids), left of the storage rack
const AGENTS_W = 126;      // which skateboard agent is doing which order, left of the queue
const BELT_W = 44;         // width of a conveyor (a skate, turned on its side on the vertical parts, fits inside)
const LANE_TOP_Y = 44;     // centre line of the top belt
const RECT_TOP = LANE_TOP_Y + BELT_W / 2 + 36;   // the rectangles start below the top belt (36 px of belt stub between)
const BELT_DROP = 58;      // from the bottom of the rectangles to the centre line of the bottom belt
let FLOOR_SIZE = { w: 940, h: 560 };   // the floor at 100%; fitFloor() scales it down to the screen
const FIT_MIN = 0.4;       // never shrink further than this (the page scrolls sideways instead)
const FIT_MAX = 1.5;       // on a big screen the floor grows up to this much, so the stations can be big
let ZONES = {};            // instance label ("Wheels B") -> { type, instance, label, box }
let RECTS = {};            // "empty" | type | "finished" -> { key, col, left, top, width, height, portX, hasBottom }
let BELTS = { topY: LANE_TOP_Y, botY: 700 };
let EMPTY_BOX = { left: FLOOR_PAD, top: RECT_TOP, width: EF_W, height: 392 };
let FINISHED_BOX = { left: 900, top: RECT_TOP, width: EF_W, height: 392 };
let QC_BOX = { left: 900, top: RECT_TOP, width: EF_W, height: 150 };   // the quality control box, right above Finished
const QC_H = 150, QC_GAP = 14;     // height of the quality control box and the space between it and Finished
const MIN_RECT_H = 2 * BOX_H + BOX_GAP + 2 * TYPE_PAD;   // the rectangles are at least two station boxes tall
const RACK_FILL = 0.92;            // the rack is drawn this full of skates (blank ones fill what the order skates leave free)

const STATION_VISUALS = {
  "Trunks":   { color: "#8a8a8f", icon: `<rect x="18" y="8" width="10" height="64" rx="3"/><rect x="72" y="8" width="10" height="64" rx="3"/>` },
  "Wheels":   { color: "#4a90d9", icon: `<circle cx="30" cy="40" r="16"/><circle cx="70" cy="40" r="16"/>` },
  "Torque":   { color: "#7ee08a", icon: `<circle cx="50" cy="32" r="14" fill="none"/><rect x="46" y="4" width="8" height="20" rx="2"/>` },
  "Optional": { color: "#bbbbbb", icon: `<path d="M20 15 Q50 2 80 15 L80 60 Q50 73 20 60 Z" fill="none"/>` },
};

function infoLabel(info) {
  return info.instance_label || `${info.station} ${info.instance ?? ""}`.trim();
}

function computeLayout(stationsInfo) {
  const byType = {};
  for (const info of stationsInfo) (byType[info.station] = byType[info.station] || []).push(info);
  const types = [...TYPE_ORDER.filter(t => byType[t]), ...Object.keys(byType).filter(t => !TYPE_ORDER.includes(t))];
  const maxRows = Math.max(1, ...types.map(t => byType[t].length));
  const innerH = maxRows * (BOX_H + BOX_GAP) - BOX_GAP;   // as tall as the tallest station column
  const rectH = Math.max(innerH + 2 * TYPE_PAD, MIN_RECT_H);   // Finished needs room under the quality control box

  const zones = {}, rects = {};
  let x = FLOOR_PAD + AGENTS_W + 6 + ORDERS_W + 6;
  rects.empty = { key: "empty", col: -1, left: x, top: RECT_TOP, width: EF_W, height: rectH, hasBottom: false };
  x += EF_W + TYPE_GAP;
  types.forEach((type, col) => {
    rects[type] = { key: type, col, left: x, top: RECT_TOP, width: TYPE_W, height: rectH, hasBottom: true };
    byType[type].slice().sort((a, b) => String(a.instance).localeCompare(String(b.instance))).forEach((info, row) => {
      const label = infoLabel(info);
      zones[label] = {
        type, instance: info.instance, label,
        box: { left: x + TYPE_PAD, top: RECT_TOP + TYPE_PAD + row * (BOX_H + BOX_GAP), width: BOX_W, height: BOX_H },
      };
    });
    x += TYPE_W + TYPE_GAP;
  });
  // the last column: the quality control box on top (the top belt ends there), Finished right under it
  rects.qc = { key: "qc", col: types.length, left: x, top: RECT_TOP, width: EF_W, height: QC_H, hasBottom: false };
  rects.finished = { key: "finished", col: types.length, left: x, top: RECT_TOP + QC_H + QC_GAP, width: EF_W,
                     height: rectH - QC_H - QC_GAP, hasBottom: false };
  for (const r of Object.values(rects)) r.portX = r.left + r.width / 2;   // belts meet a rectangle at its middle

  const botY = RECT_TOP + rectH + BELT_DROP;
  return {
    zones, rects, types,
    empty: rects.empty,
    finished: rects.finished,
    qc: rects.qc,
    belts: { topY: LANE_TOP_Y, botY },
    queueLeft: FLOOR_PAD + AGENTS_W + 6,
    width: x + EF_W + FLOOR_PAD,
    height: botY + BELT_W / 2 + 36,
  };
}

function zonePoints(zone) {
  const b = zone.box;
  const y = b.top + 40;
  return {
    entrance: { left: b.left + 8, top: y },
    inside: { left: b.left + b.width / 2 - 35, top: y },
    exit: { left: b.left + b.width - 78, top: y },
  };
}

function insideSlotFor(zone, tableIndex) {
  const pts = zonePoints(zone);
  const off = (tableIndex - 1) * 8;
  return { left: pts.inside.left + off, top: pts.inside.top + off };
}

// Waiting area of an instance: 3 x 2 grid under the work row (extra skates stack with a small offset).
function queueSlot(zone, idx) {
  const b = zone.box;
  const layer = Math.floor(idx / 6), i = idx % 6;
  return { left: b.left + 3 + (i % 3) * 72 + layer * 4, top: b.top + 96 + Math.floor(i / 3) * 40 + layer * 4 };
}

// Finished box: finished skates are small circles, three in a row (extra ones stack with a small offset).
function finishedSlot(box, idx) {
  const cols = 3, rows = Math.max(1, Math.floor((box.height - 44) / 40));
  const cap = cols * rows, layer = Math.floor(idx / cap), i = idx % cap;
  const cx = box.left + 30 + (i % cols) * 50 + layer * 4, cy = box.top + 46 + Math.floor(i / cols) * 40 + layer * 4;
  return { left: cx - SPRITE_W / 2, top: cy - SPRITE_H / 2 };
}

// How many skates the storage rack holds (two columns, as many rows as fit).
function rackCapacity() { return 2 * Math.max(1, Math.floor((EMPTY_BOX.height - 40) / 40)); }

// The conveyor names of the factory (SkateArtifact.startTransit) -> the boxes of the floor.
function rideKey(name) {
  return { StorageRack: "empty", Empty: "empty", QualityControl: "qc", Finished: "finished" }[name] || name;
}

// Empty / Finished boxes: skates stack top to bottom in two columns (extra skates stack with a small offset).
function columnSlot(box, idx) {
  const cols = 2, rows = Math.max(1, Math.floor((box.height - 40) / 40));
  const cap = cols * rows, layer = Math.floor(idx / cap), i = idx % cap;
  return { left: box.left + 8 + (i % cols) * 72 + layer * 5, top: box.top + 34 + Math.floor(i / cols) * 40 + layer * 5 };
}

let floorSignature = "";
const stationBoxEls = {};
let lastQueue = null;      // { ids, pending, claimed, workers, ... } of the last poll of /queue/
let shownQueueIds = new Set();   // ids drawn in the queue strip the last time (to pop the new ones)
let shownQueueSig = "";          // what the strip shows now: it is only redrawn when this changes
let shownAgentsSig = "";         // same for the agents panel
let shownBlanks = -1;            // how many blank skates the rack shows now

// Everything on the floor (boxes, belts, queue, skates, arrows) is drawn at a fixed size and then scaled as ONE piece so
// that the whole floor fits the window: width and height. It shrinks on a small window and grows (up to FIT_MAX) on a big one.
function fitFloor() {
  const fit = document.getElementById("floor-fit"), floor = document.getElementById("factory-floor"), mount = document.getElementById("stations");
  if (!fit || !floor || !mount) return;
  const availW = document.documentElement.clientWidth - 48;                       // body padding
  const top = mount.getBoundingClientRect().top + (window.scrollY || 0);          // where the floor starts on the page
  const availH = window.innerHeight - top - 16;
  let scale = Math.min(FIT_MAX, availW > 0 ? availW / FLOOR_SIZE.w : 1, availH > 0 ? availH / FLOOR_SIZE.h : 1);
  scale = Math.max(FIT_MIN, scale);
  floor.style.transform = Math.abs(scale - 1) > 0.001 ? `scale(${scale.toFixed(4)})` : "";
  fit.style.width = Math.round(FLOOR_SIZE.w * scale) + "px";                      // the wrapper takes the scaled size in the page
  fit.style.height = Math.round(FLOOR_SIZE.h * scale) + "px";
}
window.addEventListener("resize", fitFloor);

// The two conveyors, drawn under the boxes: a grey band with a lighter edge, branches (stubs) into every rectangle that
// can be entered from that belt, and a thin arrow outside each belt that shows the direction (as in the sketch).
function drawBelts(layout) {
  const svg = document.getElementById("belt-layer");
  if (!svg) return;
  const { rects, types, belts } = layout;
  const stops = [rects.empty, ...types.map(t => rects[t]), rects.qc];      // the last stub goes into the quality control box
  let top = `M${rects.empty.portX} ${belts.topY} H${rects.qc.portX}`;
  for (const r of stops) top += ` M${r.portX} ${belts.topY} V${r.top}`;
  let bottom = "";
  if (types.length) {
    const first = rects[types[0]], last = rects[types.at(-1)];
    bottom = `M${last.portX} ${belts.botY} H${first.portX}`;
    for (const t of types) bottom += ` M${rects[t].portX} ${belts.botY} V${rects[t].top + rects[t].height}`;
  }
  const arrowTopY = belts.topY - BELT_W / 2 - 12, arrowBotY = belts.botY + BELT_W / 2 + 12;
  svg.setAttribute("width", layout.width);
  svg.setAttribute("height", layout.height);
  svg.innerHTML = `
    <defs><marker id="belt-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="8" markerHeight="8" orient="auto"><path d="M0 0 L10 5 L0 10 z" fill="#8a8a8f"/></marker></defs>
    <path class="belt-edge" d="${top}" stroke-width="${BELT_W + 6}"/>
    <path class="belt-fill" d="${top}" stroke-width="${BELT_W}"/>
    ${bottom ? `<path class="belt-edge" d="${bottom}" stroke-width="${BELT_W + 6}"/><path class="belt-fill" d="${bottom}" stroke-width="${BELT_W}"/>` : ""}
    <line class="belt-dir" x1="${rects.empty.portX + 40}" y1="${arrowTopY}" x2="${rects.finished.portX - 40}" y2="${arrowTopY}" marker-end="url(#belt-arrow)"/>
    ${types.length ? `<line class="belt-dir" x1="${rects[types.at(-1)].portX}" y1="${arrowBotY}" x2="${rects[types[0]].portX}" y2="${arrowBotY}" marker-end="url(#belt-arrow)"/>` : ""}`;
}

function buildFloor(layout) {
  const mount = document.getElementById("stations");
  if (!mount) return;
  let floor = document.getElementById("factory-floor");
  if (!floor) {
    mount.innerHTML = `<div class="floor-fit" id="floor-fit"><div class="factory-floor" id="factory-floor"></div></div>`;
    floor = document.getElementById("factory-floor");
  }
  floor.querySelectorAll(".floor-box, .orders-queue, .orders-agents, .rack-blanks").forEach(el => el.remove());   // sprites are kept
  for (const k of Object.keys(stationBoxEls)) delete stationBoxEls[k];

  ZONES = layout.zones;
  RECTS = layout.rects;
  BELTS = layout.belts;
  EMPTY_BOX = layout.empty;
  FINISHED_BOX = layout.finished;
  QC_BOX = layout.qc;
  floor.style.width = layout.width + "px";
  floor.style.height = layout.height + "px";
  FLOOR_SIZE = { w: layout.width, h: layout.height };
  fitFloor();

  // belt layer: first child, so the boxes (which come later) hide the ends of the stubs
  let belts = document.getElementById("belt-layer");
  if (!belts) {
    belts = document.createElementNS(SVG_NS, "svg");
    belts.id = "belt-layer";
    belts.setAttribute("class", "belt-layer");
    floor.insertBefore(belts, floor.firstChild);
  }
  drawBelts(layout);

  // travel-line layer (kept between rebuilds; positions changed, so old lines are dropped)
  let layer = document.getElementById("travel-layer");
  if (!layer) {
    layer = document.createElementNS(SVG_NS, "svg");
    layer.id = "travel-layer";
    layer.setAttribute("class", "travel-layer");
    layer.innerHTML = `<g id="travel-lines"></g><g id="route-layer"></g>`;
    floor.appendChild(layer);
  }
  layer.setAttribute("width", layout.width);
  layer.setAttribute("height", layout.height);
  document.getElementById("travel-lines").innerHTML = "";
  resetSprites(); // every skate is put straight at its place in the new layout
  routeSig = "";

  // the queue of new orders: a vertical line on the left of the storage rack, the ids of the waiting orders stacked top to bottom
  const queue = document.createElement("div");
  queue.className = "orders-queue";
  queue.id = "orders-queue";
  Object.assign(queue.style, { left: layout.queueLeft + "px", top: RECT_TOP + "px", width: ORDERS_W + "px", height: layout.empty.height + "px" });
  queue.innerHTML = `<div class="oq-head"><span class="oq-count">0</span><span class="oq-cap">queue</span></div><div class="oq-line"></div><div class="oq-ids"></div>`;
  floor.appendChild(queue);
  shownQueueIds = new Set();
  shownQueueSig = "";
  renderQueue(lastQueue);

  // the skateboard agents, left of the queue: one row each, with the order it is doing right now
  const agents = document.createElement("div");
  agents.className = "orders-agents";
  agents.id = "orders-agents";
  Object.assign(agents.style, { left: FLOOR_PAD + "px", top: RECT_TOP + "px", width: AGENTS_W + "px", height: layout.empty.height + "px" });
  agents.innerHTML = `<div class="oa-head"><span class="oa-count">0/0</span><span class="oa-cap">agents busy</span></div><div class="oa-rows"></div>`;
  floor.appendChild(agents);
  shownAgentsSig = "";
  renderAgents(lastQueue);

  for (const [cls, box, text] of [["ef-empty-box rack-box", EMPTY_BOX, "Storage rack"], ["ef-qc-box", QC_BOX, "Quality control"],
                                  ["ef-finished-box", FINISHED_BOX, "Finished"]]) {
    const el = document.createElement("div");
    el.className = `floor-box ef-box ${cls}`;
    Object.assign(el.style, { left: box.left + "px", top: box.top + "px", width: box.width + "px", height: box.height + "px" });
    el.innerHTML = `<div class="ef-label">${text}</div>`;
    floor.appendChild(el);
  }
  // the blank skates of the storage rack (drawn under the order skates: those are added to the floor later)
  const blanks = document.createElement("div");
  blanks.className = "rack-blanks";
  blanks.id = "rack-blanks";
  floor.appendChild(blanks);
  shownBlanks = -1;

  // one rectangle per station type, then the instance boxes inside it
  for (const type of layout.types) {
    const r = RECTS[type];
    const visual = STATION_VISUALS[type] || { color: "#666" };
    const el = document.createElement("div");
    el.className = "floor-box type-rect";
    el.title = type;
    Object.assign(el.style, { left: r.left + "px", top: r.top + "px", width: r.width + "px", height: r.height + "px", borderTopColor: visual.color });
    floor.appendChild(el);
  }

  for (const [label, zone] of Object.entries(ZONES)) {
    const visual = STATION_VISUALS[zone.type] || { color: "#666", icon: "" };
    const box = document.createElement("div");
    box.className = "floor-box station-box";
    box.id = "station-box-" + label.replace(/\s+/g, "-");
    Object.assign(box.style, {
      left: zone.box.left + "px", top: zone.box.top + "px",
      width: zone.box.width + "px", height: zone.box.height + "px",
      borderLeftColor: visual.color, borderLeftWidth: "4px",
    });
    box.innerHTML = `
      <div class="station-box-label"><span class="st-type">${zone.type}</span><span class="st-inst" style="background:${visual.color}">${zone.instance ?? ""}</span></div>
      <div class="station-queue-count">queue <b>0</b></div>
      <div class="station-flags"></div>
      <div class="station-stats"><span class="station-effects"></span><span class="station-energy"></span></div>
      <div class="queue-caption">waiting</div>
      <svg class="station-icon" viewBox="0 0 100 80" style="stroke:${visual.color}">${visual.icon}</svg>
    `;
    floor.appendChild(box);
    stationBoxEls[label] = box;
  }
}

// The queue left of the storage rack (GET /queue/): the ids of the orders waiting for a free skateboard agent, stacked top to
// bottom in the order they will be taken (the next one on top). An order keeps its id: its skate shows up on the storage rack
// with the same number. What does not fit is summed up as "+N".
function renderQueue(q) {
  const el = document.getElementById("orders-queue");
  if (!el || !q) return;
  const ids = Array.isArray(q.ids) ? q.ids : [];
  const pending = q.pending ?? ids.length;
  el.querySelector(".oq-count").textContent = pending;
  const cap = Math.max(1, Math.floor((EMPTY_BOX.height - 62) / 26));          // chips that fit under the header
  const shown = ids.length > cap ? ids.slice(0, cap - 1) : ids;
  const hidden = ids.length - shown.length;
  const sig = ids.join(",") + "|" + cap;
  const assigned = new Map((Array.isArray(q.orders) ? q.orders : []).map(o => [o.id, o.assigned_agent]));
  if (sig !== shownQueueSig) {          // redraw only on a change: every poll would cancel the pop animation of a new id
    el.querySelector(".oq-ids").innerHTML = shown.map((id, i) => {
      const isNew = shownQueueIds.size > 0 && !shownQueueIds.has(id);          // not on the very first draw
      return `<div class="oq-id${i === 0 ? " next" : ""}${isNew ? " new" : ""}" title="order ${id}${i === 0 ? " (next to be taken)" : ""}: ${assigned.get(id) || "unassigned"}">${id}</div>`;
    }).join("") + (hidden > 0 ? `<div class="oq-id more" title="${hidden} more order${hidden === 1 ? "" : "s"} waiting">+${hidden}</div>` : "");
    shownQueueIds = new Set(ids);
    shownQueueSig = sig;
  }
  el.title = `${pending} new order${pending === 1 ? "" : "s"} waiting for a free skateboard agent`
    + ` (${q.workers ?? 0} skateboard agents, ${q.claimed ?? 0} order${q.claimed === 1 ? "" : "s"} just taken)`;
}

// Who is doing what (GET /queue/ "agents"): one row per skateboard agent of the pool with the order it works on.
//   building: it owns the skate of that order (the order's colour);  taking: it has just taken the order, the skate is not made yet
//   (dashed);  idle: it waits for an order. Pointing at an order shows its route on the floor, like pointing at its skate.
function renderAgents(q) {
  const el = document.getElementById("orders-agents");
  if (!el || !q || !Array.isArray(q.agents)) return;
  const agents = q.agents;
  const sig = JSON.stringify(agents);
  if (sig === shownAgentsSig) return;                 // redraw only when something changed
  shownAgentsSig = sig;
  const busy = agents.filter(a => a.state !== "idle").length;
  el.querySelector(".oa-count").textContent = `${busy}/${agents.length}`;
  const cap = Math.max(1, Math.floor((EMPTY_BOX.height - 62) / 26));
  const shown = agents.length > cap ? agents.slice(0, cap - 1) : agents;
  el.querySelector(".oa-rows").innerHTML = shown.map(a => {
    const short = String(a.name).replace(/^skate_handler/, "skate_handler");
    const color = a.color || NO_HANDLER_COLOR;  
    const what = a.state === "idle" ? `<span class="oa-order none">idle</span>`
      : `<span class="oa-order ${a.state}" data-order="${a.order}" style="background:${color}">${a.order}</span>`;
    return `<div class="oa-row ${a.state}" title="${a.name} (colour ${color}): ${a.state === "idle" ? "waiting for an order" : (a.state === "taking" ? "has taken order " : "is building order ") + a.order}"><span class="oa-name"><span class="oa-dot" style="background:${color}"></span>${short}</span>${what}</div>`;
  }).join("") + (agents.length > shown.length ? `<div class="oa-row"><span class="oa-name">+${agents.length - shown.length} more</span></div>` : "");
  el.querySelectorAll(".oa-order[data-order]").forEach(chip => {
    const id = Number(chip.dataset.order);
    chip.addEventListener("mouseenter", () => { highlightId = id; drawRoute(); });
    chip.addEventListener("mouseleave", () => { highlightId = null; drawRoute(); });
  });
}

// The storage rack is always full: the order skates on it take the top slots (oldest first), blank skates fill the rest. A
// handler that accepts an order writes it on the top blank skate: that blank becomes the order's skate, in the handler's colour.
function renderRackBlanks(inRack) {
  const el = document.getElementById("rack-blanks");
  if (!el) return;
  const cap = rackCapacity(), n = Math.max(0, cap - inRack);
  if (n === shownBlanks) return;
  shownBlanks = n;
  let html = "";
  for (let i = inRack; i < cap; i++) {
    const p = columnSlot(EMPTY_BOX, i);
    html += `<div class="skate-sprite blank-skate" style="left:${p.left}px;top:${p.top}px">${blankSkateSVG()}</div>`;
  }
  el.innerHTML = html;
  el.title = `${n} blank skates on the rack`;
}

// --- Routes, the sprite animator, travel lines ---
// A skate never crosses the floor in a straight line. Between two station-type rectangles it rides a belt:
//   jump to the rectangle's edge -> belt stub -> along the belt -> belt stub into the next rectangle -> jump to the box.
// Going right (and out of Empty, into Finished) uses the top belt, going left uses the bottom belt.
// Every move leaves an arrow INSIDE the belt (with the order number on it); it is drawn while the skate rides,
// stays for a few seconds and fades. Moves inside one rectangle are short thin arrows. Hover a skate for its whole route.
 
const SVG_NS = "http://www.w3.org/2000/svg";
const SPRITE_W = 70, SPRITE_H = 35;
// A ride on the conveyor takes exactly as long as the FACTORY says (SkateArtifact.startTransit; the belt speed is a setting of
// the factory, changed with the selector through /belt/), so what is drawn is what happens. These are only for the short
// jumps inside a rectangle and as a fallback when the factory reports no ride (belt switched off): px per ms, never faster
// than minJump ms.
const MOVE = { belt: 0.5, jump: 0.4, minJump: 500 };
const UI_PREFS = { lines: true, jumps: true };     // jumps: the small travel lines of the moves inside a station block
let beltSpeed = "slow";        // the factory's belt speed, as last reported by /belt/
const sprites = new Map();     // orderId -> { el, x, y (centre as drawn), segs (still to ride), tx, ty, zone (where it is going), deg }
let highlightId = null;        // skate under the mouse
let selectedOrderId = null;    // finished order clicked on the floor: its rows in the Orders table are highlighted
let routeSig = "";             // what the route layer shows now (avoids restarting its animation every poll)
let lastData = null;           // { orders, stationsInfo } of the last poll

// Colours come from the skate_handlers: an order takes the colour of the handler that created its skate (order.handler_color,
// set when the skate artifact is made). Before that it has none: in the queue an order is a white circle.
const NO_HANDLER_COLOR = "#9aa0a6";
const orderColors = new Map();      // order id -> its handler's colour, filled from /orders/
function orderColor(id) { return orderColors.get(id) || NO_HANDLER_COLOR; }
// The number of a finished skate: bright green when it kept every norm, bright red after a violation. (The handlers' colours are
// never green or red, so the two cannot be confused.)
const RESULT_OK = "#00e676", RESULT_BAD = "#ff1744";
function resultColor(order) {
  const v = order.inspection ? Object.values(order.inspection) : [];
  if (v.includes("violation")) return RESULT_BAD;
  return v.length >= 4 ? RESULT_OK : "#111";
}

function applyUiPrefs() {
  const layer = document.getElementById("travel-layer");
  if (layer) {
    layer.style.display = UI_PREFS.lines ? "" : "none";
    layer.classList.toggle("no-jumps", !UI_PREFS.jumps);
  }
  const jumps = document.getElementById("opt-jumps");
  if (jumps) jumps.disabled = !UI_PREFS.lines;
}

function initControls() {
  try { Object.assign(UI_PREFS, JSON.parse(localStorage.getItem("skt-ui") || "{}")); } catch (e) { /* no storage: defaults */ }
  const lines = document.getElementById("opt-lines"), jumps = document.getElementById("opt-jumps"), speed = document.getElementById("opt-speed");
  if (lines) lines.checked = !!UI_PREFS.lines;
  if (jumps) jumps.checked = !!UI_PREFS.jumps;
  const save = () => { try { localStorage.setItem("skt-ui", JSON.stringify({ lines: UI_PREFS.lines, jumps: UI_PREFS.jumps })); } catch (e) { /* ignore */ } applyUiPrefs(); };
  if (lines) lines.addEventListener("change", () => { UI_PREFS.lines = lines.checked; save(); });
  if (jumps) jumps.addEventListener("change", () => { UI_PREFS.jumps = jumps.checked; save(); });
  document.addEventListener("keydown", e => { if (e.key === "Escape" && selectedOrderId != null) selectOrder(null); });
  // the belt speed belongs to the factory: the selector changes it there (the next ride uses it) ...
  if (speed) speed.addEventListener("change", () => {
    beltSpeed = speed.value;
    fetch("/belt/?speed=" + encodeURIComponent(speed.value)).catch(() => { /* factory not reachable: the next poll shows the real value */ });
  });
  applyUiPrefs();
}

// Which rectangle is this zone in? An instance label ("Wheels B") is in the "Wheels" rectangle; a rectangle key is itself.
function rectOfZone(zoneKey) {
  if (RECTS[zoneKey]) return RECTS[zoneKey];            // "empty", "finished" or a station type: the rectangle itself
  const z = ZONES[zoneKey];
  return z ? (RECTS[z.type] || null) : null;
}

// The path from one drawn position to another, as segments { x0, y0, x1, y1, kind: "jump" | "belt" } (centres of the skate).
function routeSegs(from, fromZone, to, toZone) {
  const seg = (a, b, kind) => ({ x0: a.x, y0: a.y, x1: b.x, y1: b.y, kind });
  const ra = rectOfZone(fromZone), rb = rectOfZone(toZone);
  if (!ra || !rb || ra === rb) return [seg(from, to, "jump")];          // same rectangle: just jump inside it
  const top = rb.col > ra.col;                                           // right: top belt, left: bottom belt
  if (!top && !(ra.hasBottom && rb.hasBottom)) return [seg(from, to, "jump")];   // no belt there (cannot happen in a normal run)
  const beltY = top ? BELTS.topY : BELTS.botY;
  const edge = r => ({ x: r.portX, y: top ? r.top : r.top + r.height });
  const pa = edge(ra), pb = edge(rb);
  const path = [
    seg(from, pa, "jump"),
    seg(pa, { x: pa.x, y: beltY }, "belt"),
    seg({ x: pa.x, y: beltY }, { x: pb.x, y: beltY }, "belt"),
    seg({ x: pb.x, y: beltY }, pb, "belt"),
    seg(pb, to, "jump"),
  ];
  return path.filter(s => Math.hypot(s.x1 - s.x0, s.y1 - s.y0) > 0.5);
}

function segDur(s, sp) {
  const len = Math.hypot(s.x1 - s.x0, s.y1 - s.y0);
  return s.kind === "belt" ? len / sp.belt : Math.max(len / sp.jump, sp.minJump);
}

// A ride that must take `budget` ms in all: the jumps at its ends are short, the rest of the time is shared by the belt
// segments in proportion to their length (so the skate keeps one constant speed on the belt).
function fitSegs(segs, budget) {
  const jumps = segs.filter(s => s.kind === "jump"), belts = segs.filter(s => s.kind === "belt");
  const jumpMs = belts.length ? Math.min(MOVE.minJump, budget / (2 * Math.max(1, jumps.length))) : budget / Math.max(1, jumps.length);
  jumps.forEach(s => { s.dur = jumpMs; });
  const beltLen = belts.reduce((a, s) => a + Math.hypot(s.x1 - s.x0, s.y1 - s.y0), 0);
  const beltMs = Math.max(0, budget - jumpMs * jumps.length);
  belts.forEach(s => { s.dur = beltLen > 0 ? beltMs * Math.hypot(s.x1 - s.x0, s.y1 - s.y0) / beltLen : 0; });
}

function placeSprite(st) {
  st.el.style.left = (st.x - SPRITE_W / 2).toFixed(1) + "px";
  st.el.style.top = (st.y - SPRITE_H / 2).toFixed(1) + "px";
}

// On the vertical part of a belt the skate is turned on its side so it fits the belt; everywhere else it lies flat.
function setOrientation(st, seg) {
  const vertical = seg && seg.kind === "belt" && Math.abs(seg.x1 - seg.x0) < Math.abs(seg.y1 - seg.y0);
  const deg = vertical ? (seg.y1 > seg.y0 ? 90 : -90) : 0;
  if (st.deg !== deg) { st.deg = deg; st.el.style.transform = deg ? `rotate(${deg}deg)` : ""; }
}

// ms the skate still needs for the moves it is already making
function queuedMs(st, now) {
  let ms = 0;
  for (const s of st.segs) ms += s.dur;
  if (st.segs.length && st.segs[0].start != null) ms -= now - st.segs[0].start;
  return Math.max(0, ms);
}

// Constant speed along the segments, one after the other. A skate that gets a new target while it is still riding
// finishes that ride first and then continues: its route is always made of belts, never a shortcut across the floor.
function stepSprites(now) {
  for (const st of sprites.values()) {
    let moved = false;
    while (st.segs.length) {
      const s = st.segs[0];
      if (s.start == null) s.start = now;
      const elapsed = now - s.start;
      if (elapsed >= s.dur) {
        st.x = s.x1; st.y = s.y1; moved = true;
        st.segs.shift();
        if (st.segs.length) st.segs[0].start = s.start + s.dur;    // the next one starts exactly when this one ended
        continue;
      }
      const f = elapsed / s.dur;
      st.x = s.x0 + (s.x1 - s.x0) * f;
      st.y = s.y0 + (s.y1 - s.y0) * f;
      moved = true;
      setOrientation(st, s);
      break;
    }
    if (!st.segs.length) setOrientation(st, null);
    if (moved) placeSprite(st);
  }
  requestAnimationFrame(stepSprites);
}

// A new layout: nothing can be on its old path any more, every skate is put at its new place by the next update.
function resetSprites() {
  for (const st of sprites.values()) { st.segs = []; st.tx = null; st.ty = null; setOrientation(st, null); }
}

// Whatever the skate was still doing is finished at once: it starts the next move from where the factory last put it. The
// drawing never falls behind the factory by more than the move that is going on.
function snapSprite(st) {
  if (st.tx === null) return;
  st.segs = [];
  st.x = st.tx; st.y = st.ty;
  placeSprite(st);
}

// opts.ms: the move must take exactly that long (a conveyor ride timed by the factory).
function moveSprite(st, to, zoneKey, opts = {}) {
  const now = performance.now();
  if (opts.ms || queuedMs(st, now) > 1500) snapSprite(st);                  // never queue up behind older moves
  const segs = routeSegs({ x: st.tx, y: st.ty }, st.zone, to, zoneKey);     // from where it is GOING (the end of its queue)
  if (opts.ms) fitSegs(segs, opts.ms); else segs.forEach(s => { s.dur = segDur(s, MOVE); });
  const wait = queuedMs(st, now);
  let t = wait;
  for (const s of segs) { s.t0 = t; t += s.dur; }                           // s.t0: ms from now until this segment starts
  st.segs.push(...segs);
  addTravelLines(st.id, segs);
  st.tx = to.x; st.ty = to.y; st.zone = zoneKey;
}

// A conveyor ride reported by the factory (order.transit = { from, to, duration_ms, elapsed_ms, seq }): the skate rides from where
// it is to the middle of the top edge of the rectangle it is going to, in the time that is left of the ride. Planned once per ride.
function startRide(st, ride) {
  if (st.rideSeq === ride.seq) return;
  st.rideSeq = ride.seq;
  const key = rideKey(ride.to);
  const r = RECTS[key];
  if (!r) return;
  if (st.tx === null) {                                    // first seen in the middle of a ride (page opened later)
    const fr = RECTS[rideKey(ride.from)] || r;
    const leavesBelow = fr !== r && r.col < fr.col && r.hasBottom && fr.hasBottom;     // it left along the bottom belt
    st.x = st.tx = fr.portX; st.y = st.ty = leavesBelow ? fr.top + fr.height : fr.top; st.zone = rideKey(ride.from);
    placeSprite(st);
  }
  // A ride into the quality control box ends INSIDE it (in a free place), so the skate is seen waiting there for the whole
  // inspection; every other ride ends at the edge of its box, and the skate then moves to its place inside.
  // the edge the belt reaches: the top of the block when the ride came along the top belt (to the right), the bottom when it
  // came along the bottom belt (to the left); the skate does not cross the whole block to its top first
  const from = rectOfZone(st.zone);
  const viaBottom = from && from !== r && r.col < from.col && r.hasBottom && from.hasBottom;
  let target = { x: r.portX, y: viaBottom ? r.top + r.height : r.top };
  if (key === "qc") {
    const busy = [...sprites.values()].filter(o => o !== st && o.zone === "qc").length;
    const p = columnSlot(QC_BOX, busy);
    target = { x: p.left + SPRITE_W / 2, y: p.top + SPRITE_H / 2 };
  }
  moveSprite(st, target, key, { ms: Math.max(300, ride.duration_ms - (ride.elapsed_ms || 0)) });
}

function arrowHead(x1, y1, x2, y2, size, spread = 0.45) {
  const ang = Math.atan2(y2 - y1, x2 - x1);
  return [[x2, y2], [x2 - size * Math.cos(ang - spread), y2 - size * Math.sin(ang - spread)], [x2 - size * Math.cos(ang + spread), y2 - size * Math.sin(ang + spread)]]
    .map(p => p.map(v => v.toFixed(1)).join(",")).join(" ");
}

// The arrows of one move. The belt part is one thick arrow inside the belt with the order number on it (like the sketch): it is
// there, complete, as soon as the skate has its destination, and stays until a few seconds after the skate has arrived. The
// jumps inside a rectangle get thin arrows that are drawn while the skate jumps.
// Arrows on the belt never lie on top of each other: each one gets its own lane, a line parallel to the belt's centre line. A lane
// is free again when its arrow has faded. With more arrows than lanes, the lane that frees first is shared.
const LANE_OFFSETS = [0, -7, 7, -14, 14, -21, 21];     // px from the belt's centre line (the belt is 44 px wide)
const laneUntil = LANE_OFFSETS.map(() => 0);           // performance.now() at which each lane is free again
function takeLane(busyMs) {
  const now = performance.now();
  let lane = laneUntil.findIndex(t => t <= now);
  if (lane < 0) lane = laneUntil.indexOf(Math.min(...laneUntil));
  laneUntil[lane] = now + busyMs;
  return lane;
}

// The same path moved sideways by d px (to the left of its direction of travel); the corners stay square.
function offsetPath(pts, d) {
  if (!d) return pts.map(p => ({ ...p }));
  const normals = pts.slice(1).map((p, i) => {
    const dx = p.x - pts[i].x, dy = p.y - pts[i].y, len = Math.hypot(dx, dy) || 1;
    return { x: dy / len, y: -dx / len };
  });
  return pts.map((p, k) => {
    const a = normals[Math.max(0, k - 1)], b = normals[Math.min(normals.length - 1, k)];
    const dot = a.x * b.x + a.y * b.y, scale = d / (1 + (dot > -0.99 ? dot : 0));
    return { x: p.x + (a.x + b.x) * scale, y: p.y + (a.y + b.y) * scale };
  });
}

function addTravelLines(orderId, segs) {
  const group = document.getElementById("travel-lines");
  if (!group || !UI_PREFS.lines) return;
  const color = orderColor(orderId);
  const hold = 3500, fade = 1500;
  const add = (delay, dur, hold_, html, opacity, formed = false, extraClass = "") => {
    const g = document.createElementNS(SVG_NS, "g");
    g.setAttribute("class", (formed ? "travel-seg formed" : "travel-seg") + extraClass);  // formed: shown complete at once, not drawn over time
    g.style.setProperty("--delay", delay + "ms");
    g.style.setProperty("--dur", dur + "ms");
    g.style.setProperty("--fade-delay", (delay + dur + hold_) + "ms");
    g.style.opacity = opacity;
    g.innerHTML = html;
    group.appendChild(g);
    setTimeout(() => g.remove(), delay + dur + hold_ + fade + 200);
    while (group.childElementCount > 80) group.firstElementChild.remove();   // never let them pile up
  };

  const belt = segs.filter(s => s.kind === "belt");
  if (belt.length) {
    const delay = belt[0].t0, dur = belt.reduce((a, s) => a + s.dur, 0);
    const lane = takeLane(delay + dur + hold + fade);
    const centre = [{ x: belt[0].x0, y: belt[0].y0 }, ...belt.map(s => ({ x: s.x1, y: s.y1 }))];
    const pts = offsetPath(centre, LANE_OFFSETS[lane]);
    const f = v => v.toFixed(1);
    // the order number sits on the longest part of the ride, in this arrow's lane
    let ri = 0;
    for (let i = 1; i < pts.length - 1; i++) if (Math.hypot(pts[i + 1].x - pts[i].x, pts[i + 1].y - pts[i].y) > Math.hypot(pts[ri + 1].x - pts[ri].x, pts[ri + 1].y - pts[ri].y)) ri = i;
    const mx = (pts[ri].x + pts[ri + 1].x) / 2, my = (pts[ri].y + pts[ri + 1].y) / 2;
    // a big arrowhead at the end of the path; the line stops inside it so its end does not poke through the tip
    const p1 = pts.at(-2), p2 = pts.at(-1), HEAD = 20;
    const back = Math.min(HEAD * 0.6, Math.hypot(p2.x - p1.x, p2.y - p1.y) / 2), len = Math.hypot(p2.x - p1.x, p2.y - p1.y) || 1;
    const lineEnd = { x: p2.x - (p2.x - p1.x) / len * back, y: p2.y - (p2.y - p1.y) / len * back };
    const linePts = [...pts.slice(0, -1), lineEnd];
    add(delay, dur, hold,
      `<polyline class="travel-line" pathLength="1" points="${linePts.map(p => `${f(p.x)},${f(p.y)}`).join(" ")}" stroke="${color}" stroke-width="5"/>`
      + `<polygon class="travel-head" points="${arrowHead(p1.x, p1.y, p2.x, p2.y, HEAD, 0.5)}" fill="${color}" stroke="#111" stroke-width="1.2" stroke-linejoin="round"/>`
      + `<g class="travel-tag"><ellipse cx="${f(mx)}" cy="${f(my)}" rx="16" ry="11" fill="#fff" stroke="${color}" stroke-width="2"/>`
      + `<text x="${f(mx)}" y="${f(my)}">${orderId}</text></g>`, 0.95, true);
  }
  for (const s of segs) {
    if (s.kind !== "jump" || Math.hypot(s.x1 - s.x0, s.y1 - s.y0) < 20) continue;   // a few pixels are not worth a line
    if (!UI_PREFS.jumps) continue;                                                     // "Small travel lines" switched off
    add(s.t0, s.dur, 1000,
      `<path class="travel-line" pathLength="1" d="M${s.x0.toFixed(1)} ${s.y0.toFixed(1)} L${s.x1.toFixed(1)} ${s.y1.toFixed(1)}" stroke="${color}" stroke-width="1.6"/>`
      + `<polygon class="travel-head" points="${arrowHead(s.x0, s.y0, s.x1, s.y1, 9, 0.5)}" fill="${color}"/>`, 0.7, false, " travel-jump");
  }
}

// The whole route of one order: Empty -> every station instance it used (numbered) -> Finished, along the belts.
function routePoints(order, stationsInfo) {
  const centre = p => ({ x: p.left + SPRITE_W / 2, y: p.top + SPRITE_H / 2 });
  let cur = centre(columnSlot(EMPTY_BOX, 0)), curZone = "empty";
  const pts = [{ ...cur }];
  const go = (to, zone, n) => {
    for (const s of routeSegs(cur, curZone, to, zone)) pts.push({ x: s.x1, y: s.y1 });
    pts.at(-1).n = n;
    cur = to; curZone = zone;
  };
  pathSteps(order, stationsInfo).steps.forEach((s, i) => {
    const label = `${s.station} ${s.instance}`;
    const zone = ZONES[label];
    if (zone) go(centre(zonePoints(zone).inside), label, i + 1);
  });
  if (order.inspected || order.stage === "inspection" || order.finished_at) go(centre(columnSlot(QC_BOX, 0)), "qc", null);
  if (order.finished_at) go(centre(finishedSlot(FINISHED_BOX, 0)), "finished", null);
  return pts;
}

function drawRoute() {
  const g = document.getElementById("route-layer");
  if (!g) return;
  const order = highlightId != null && lastData ? lastData.orders.find(o => o.id === highlightId) : null;
  const pts = order && UI_PREFS.lines ? routePoints(order, lastData.stationsInfo) : [];
  const sig = pts.length > 1 ? highlightId + ":" + pts.map(p => `${p.x},${p.y}`).join(" ") : "";
  if (sig === routeSig) return;
  routeSig = sig;
  if (!sig) { g.innerHTML = ""; return; }
  const color = orderColor(order.id);
  g.innerHTML = `<polyline class="route-line" points="${pts.map(p => `${p.x.toFixed(1)},${p.y.toFixed(1)}`).join(" ")}" stroke="${color}" stroke-width="3" opacity="0.9"/>`
    + pts.filter(p => p.n).map(p => `<g class="route-dot"><circle cx="${p.x.toFixed(1)}" cy="${p.y.toFixed(1)}" r="9" fill="${color}" stroke="#111" stroke-width="1"/><text x="${p.x.toFixed(1)}" y="${p.y.toFixed(1)}">${p.n}</text></g>`).join("");
}

function updateFloor(orders, stationsInfo) {
  if (!stationsInfo || !stationsInfo.length) return;
  const signature = stationsInfo.map(infoLabel).sort().join("|");
  if (signature !== floorSignature) {
    buildFloor(computeLayout(stationsInfo));
    floorSignature = signature;
  }
  const floor = document.getElementById("factory-floor");
  if (!floor) return;

  const processingByLabel = {};
  const occupiedAt = {}; // orderId -> { label, tableIndex, phase, speed, tableId }
  const queuedAt = {};   // orderId -> { label, idx }

  for (const info of stationsInfo) {
    const label = infoLabel(info);
    const box = stationBoxEls[label];
    if (box) {
      const counter = box.querySelector(".station-queue-count b");
      if (counter) counter.textContent = (info.waiting_orders || []).length;
      // Degradation: a short badge in the top left corner ("L2 x1.4"), the whole story in its tooltip, and an orange frame.
      const flags = box.querySelector(".station-flags");
      const level = info.degradation_level || 0;
      if (flags) {
        flags.textContent = info.degraded ? `\u26A0 L${level}${info.time_factor ? " \u00D7" + Number(info.time_factor).toFixed(1) : ""}` : "";
        flags.title = info.degraded
          ? `degraded: ${["", "mild", "moderate", "severe"][level] || "level " + level}, ${info.degraded_ops_remaining} passes left; `
            + `processing time \u00D7${info.time_factor}, more faults, more energy`
          : "";
        flags.classList.toggle("on", !!info.degraded);
      }
      box.classList.toggle("degraded", !!info.degraded);
      // One short line under the name: fault chance and energy per pass (slow - fast), whole numbers; exact values in the tooltip.
      const round = v => Math.round(Number(v));
      const eff = box.querySelector(".station-effects");
      if (eff) {
        eff.textContent = info.fault_chance_slow != null ? `faults ${round(info.fault_chance_slow)}\u2013${round(info.fault_chance_fast)}%` : "";
        eff.title = info.fault_chance_slow != null ? `chance of a wrong torque or colour: slow ${info.fault_chance_slow}%, fast ${info.fault_chance_fast}%` : "";
      }
      const en = box.querySelector(".station-energy");
      if (en && info.energy_slow != null) {
        en.textContent = `energy ${round(info.energy_slow)}\u2013${round(info.energy_fast)}`;
        en.title = `energy per pass: slow ${info.energy_slow}, fast ${info.energy_fast} (nominal ${info.energy_nominal}; slow x0.8, fast x1.7${info.degraded ? "; raised by degradation" : ""})`;
      }
      const stats = box.querySelector(".station-stats");
      if (stats) stats.classList.toggle("degraded", !!info.degraded);
    }

    for (const t of (info.tables || [])) {
      if (t.order_id == null) continue;
      const m = t.table.match(/#(\d+)$/);
      const phase = t.phase || "processing";
      occupiedAt[t.order_id] = { label, tableIndex: m ? Number(m[1]) : 1, phase, speed: t.speed, tableId: t.table };
      if (phase === "processing") processingByLabel[label] = true;
    }
    (info.waiting_orders || []).forEach((oid, idx) => { queuedAt[oid] = { label, idx }; });
  }

  for (const [label, box] of Object.entries(stationBoxEls)) {
    box.classList.toggle("busy-glow", !!processingByLabel[label]);
    box.classList.toggle("processing", !!processingByLabel[label]);
  }

  const activeOrders = [...orders].sort((a, b) => b.id - a.id).slice(0, 30);
  const activeIds = new Set(activeOrders.map(o => o.id));

  for (const [id, st] of sprites) {
    if (!activeIds.has(id)) { st.el.remove(); sprites.delete(id); }
  }

  lastData = { orders, stationsInfo };
  for (const o of orders) if (o.handler_color) orderColors.set(o.id, o.handler_color);

  // Where each skate is, decided before any is moved: on the rack, in the quality control box, finished, or in the line.
  const onRack = o => !o.finished_at && !occupiedAt[o.id] && !queuedAt[o.id] && !o.transit && o.stage !== "inspection" && visitedSteps(o).length === 0;
  const rackRank = new Map(), qcRank = new Map();
  activeOrders.filter(onRack).sort((a, b) => a.id - b.id).forEach((o, i) => rackRank.set(o.id, i));     // oldest on top
  activeOrders.filter(o => !o.finished_at && o.stage === "inspection" && !o.transit).sort((a, b) => a.id - b.id)
    .forEach((o, i) => qcRank.set(o.id, i));
  const emptyPos = id => columnSlot(EMPTY_BOX, rackRank.has(id) ? rackRank.get(id) : rackRank.size);
  renderRackBlanks(rackRank.size);

  // Finished box: skates are listed in the order they finished (oldest first). A new one goes to the END of the list,
  // so skates that are already there never move down; they only move up if older ones leave the 30 shown.
  const finishedRank = new Map();
  activeOrders.filter(o => o.finished_at)
    .sort((a, b) => (Date.parse(a.finished_at) - Date.parse(b.finished_at)) || (a.id - b.id))
    .forEach((o, i) => finishedRank.set(o.id, i));

  for (const order of activeOrders) {
    let st = sprites.get(order.id);
    if (!st) {
      const el = document.createElement("div");
      el.className = "skate-sprite";
      floor.appendChild(el);
      st = { id: order.id, el, x: 0, y: 0, segs: [], tx: null, ty: null, zone: null, deg: 0 };
      sprites.set(order.id, st);
      el.addEventListener("mouseenter", () => { highlightId = order.id; drawRoute(); });
      el.addEventListener("mouseleave", () => { highlightId = null; drawRoute(); });
      el.addEventListener("click", () => { if (el.classList.contains("finished-skate")) selectOrder(order.id, true); });
    }
    const el = st.el;
    const occupied = occupiedAt[order.id];
    const queued = queuedAt[order.id];

    // An order skate in its handler's colour; a finished one becomes a white circle again (number green or red).
    el.innerHTML = order.finished_at ? finishedChipSVG(order) : skateboardSVG(order, occupied?.speed || null);
    el.classList.toggle("finished-skate", !!order.finished_at);
    el.classList.toggle("selected", order.id === selectedOrderId);
    if (order.finished_at) el.title = `Order ${order.id}: click to see its details`;

    // On the conveyor: the factory reports the ride and the skate is drawn riding for exactly that long. A ride wins over the
    // table it came from: the station keeps that table busy for its exit time after the skate has left (and a skate in a ride is
    // never in a station queue: entering a station ends the ride).
    if (order.transit && !order.finished_at && RECTS[rideKey(order.transit.to)]) {
      startRide(st, order.transit);
      continue;
    }
    st.rideSeq = null;

    let pos, zoneKey;     // zoneKey: which box the skate is in (station instance label, "empty", "qc" or "finished")
    if (order.finished_at) {
      pos = finishedSlot(FINISHED_BOX, finishedRank.get(order.id)); zoneKey = "finished";
    } else if (qcRank.has(order.id)) {
      pos = columnSlot(QC_BOX, qcRank.get(order.id)); zoneKey = "qc";        // waiting in the quality control box
    } else if (occupied) {
      const zone = ZONES[occupied.label];
      zoneKey = zone ? occupied.label : "empty";
      if (!zone) pos = emptyPos(order.id);
      else if (occupied.phase === "entrance") pos = zonePoints(zone).entrance;
      else if (occupied.phase === "exit") pos = zonePoints(zone).exit;
      else pos = insideSlotFor(zone, occupied.tableIndex);
    } else if (queued) {
      const zone = ZONES[queued.label];
      zoneKey = zone ? queued.label : "empty";
      pos = zone ? queueSlot(zone, queued.idx) : emptyPos(order.id);
    } else {
      const steps = visitedSteps(order);
      const label = steps.length ? `${steps.at(-1).station} ${steps.at(-1).instance}` : null;
      const zone = label ? ZONES[label] : null;
      zoneKey = zone ? label : "empty";
      pos = zone ? zonePoints(zone).exit : emptyPos(order.id);
    }

    // A new target: the skate gets there along the belts (see routeSegs); a brand new skate simply appears at its place
    // (on the rack, in place of the top blank skate, when its skate artifact has been created).
    const to = { x: pos.left + SPRITE_W / 2, y: pos.top + SPRITE_H / 2 };
    if (st.tx === null) {
      st.x = st.tx = to.x; st.y = st.ty = to.y; st.zone = zoneKey;
      placeSprite(st);
    } else if (Math.abs(st.tx - to.x) > 1 || Math.abs(st.ty - to.y) > 1) {
      moveSprite(st, to, zoneKey);
    } else {
      st.zone = zoneKey;
    }
  }
  drawRoute();
}

// A click on a finished skate selects its order: its rows in the Orders table are highlighted and the page scrolls to them.
// Clicking the highlighted rows (or Escape) ends the selection.
function selectOrder(id, scroll = false) {
  selectedOrderId = id;
  for (const [oid, st] of sprites) st.el.classList.toggle("selected", oid === id);
  if (lastTable) renderTable(...lastTable);
  if (id == null || !scroll) return;
  const row = document.querySelector(`#orders-body tr[data-order="${id}"]`);
  if (!row) return;
  row.scrollIntoView({ behavior: "smooth", block: "start" });
}

let lastTable = null;          // the arguments of the last renderTable, to show a new selection at once

function renderTable(orders, stations, stationsInfo) {
  const body = document.getElementById("orders-body");
  if (!body) return;
  lastTable = [orders, stations, stationsInfo];

  const rows = [...orders].sort((a, b) => b.id - a.id).slice(0, 30);
  // the selected order stays in the table even when 30 newer ones have pushed it out
  const picked = selectedOrderId == null ? null : orders.find(o => o.id === selectedOrderId);
  if (picked && !rows.includes(picked)) rows.push(picked);
  body.innerHTML = rows.map(o => {
    const sel = o.id === selectedOrderId ? " selected-order" : "";
    const applied = appliedValues(o);
    const duration = checkDuration(o);
    const energy = checkEnergy(o);
    const workflow = checkWorkflow(o, stations);
    const content = checkContent(o);
    const late = duration.remaining < 0;
    const deadlineNote = duration.running
      ? (late ? `<span class="problem">overdue by ${fmtSec(-duration.remaining)}</span>` : `${fmtSec(duration.remaining)} left`)
      : (late ? `<span class="problem">finished ${fmtSec(-duration.remaining)} late</span>` : `finished ${fmtSec(duration.remaining)} early`);
    const terms = [
      o.price != null ? `Price: ${o.price}` : null,
      o.source ? `Source: ${o.source}` : null,
      o.focus && (o.focus.time || o.focus.energy || o.focus.quality)
        ? `Focus: time ${Math.round(100 * o.focus.time / (o.focus.time + o.focus.energy + o.focus.quality))}% / energy ${Math.round(100 * o.focus.energy / (o.focus.time + o.focus.energy + o.focus.quality))}% / quality ${Math.round(100 * o.focus.quality / (o.focus.time + o.focus.energy + o.focus.quality))}%`
        : null,
    ].filter(Boolean).join(" &nbsp;&nbsp; ");
    return `
    <tr class="order-row${sel}" data-order="${o.id}">
      <td>${o.id}</td>
      <td>${o.client_name}</td>
      <td class="path-cell">${pathTrail(o, stationsInfo)}<div class="mini-skate">${skateboardSVG(o)}</div></td>
      <td>${o.station_status}</td>
    </tr>
    <tr class="detail-row${sel}" data-order="${o.id}">
      <td class="detail-label">Station</td>
      <td colspan="3">${locationText(o, stationsInfo)} &nbsp; ${workflow === "ok" ? "" : badge(workflow) + " "} ${qcBadge(o, "n_complete_assembly")} ${workflow === "ok" ? "" : problemText(workflowProblems(o, stations))}</td>
    </tr>
    <tr class="detail-row${sel}" data-order="${o.id}">
      <td class="detail-label">Wanted</td>
      <td colspan="3">Front: ${o.wheel_color_front} &nbsp;&nbsp; Rear: ${o.wheel_color_rear} &nbsp;&nbsp; Torque: ${o.torque_setting}${terms ? "<br><span class=\"muted\">" + terms + "</span>" : ""}</td>
    </tr>
    <tr class="detail-row${sel}" data-order="${o.id}">
      <td class="detail-label">Applied</td>
      <td colspan="3">Front: ${applied.front ?? "--"} &nbsp;&nbsp; Rear: ${applied.rear ?? "--"} &nbsp;&nbsp; Torque: ${applied.torque ?? "--"} &nbsp; ${badge(content)} ${qcBadge(o, "n_content_correct")} ${problemText(contentProblems(o))}</td>
    </tr>
    <tr class="detail-row${sel}" data-order="${o.id}">
      <td class="detail-label">Deadline</td>
      <td colspan="3">${meter(duration.elapsed, duration.max, duration.violation)} ${fmtSec(duration.elapsed)} of ${fmtSec(duration.max)}${duration.own ? "" : " (policy limit)"} &nbsp; ${badge(duration.violation ? "bad" : "ok")} ${qcBadge(o, "n_max_duration")} <span class="muted">${deadlineNote}</span></td>
    </tr>
    <tr class="detail-row${sel}" data-order="${o.id}">
      <td class="detail-label">Energy</td>
      <td colspan="3">${meter(energy.used, energy.budget, energy.violation)} ${fmtUnits(energy.used)} of ${fmtUnits(energy.budget)} units${energy.own ? "" : " (policy limit)"} &nbsp; ${badge(energy.parts.length ? (energy.violation ? "bad" : "ok") : "unknown")} ${qcBadge(o, "n_energy_budget")}${energy.violation ? ` <span class="problem">${fmtUnits(energy.used - energy.budget)} units over budget</span>` : ""}${energy.parts.length ? `<br><span class="muted">${energy.parts.map(p => `${p.label} ${fmtUnits(p.energy)}`).join(" &nbsp;+&nbsp; ")}</span>` : ""}</td>
    </tr>
  `;
  }).join("");
  body.querySelectorAll("tr.selected-order").forEach(tr => {
    tr.title = "Click to remove the highlight";
    tr.addEventListener("click", () => selectOrder(null));
  });
}

async function tick() {
  try {
    const [orders, stationsInfo] = await Promise.all([fetchOrders(), fetchStations()]);
    try {
      const policy = await fetchPolicy();
      if (policy && typeof policy.max_duration_ms === "number") liveMaxDurationMs = policy.max_duration_ms;
      if (policy && typeof policy.energy_budget === "number") liveEnergyBudget = policy.energy_budget;
    } catch (e) {
      // /policy/ not available -- keep the fallback default.
    }
    try {
      lastQueue = await fetchQueue();         // orders waiting for a free skateboard agent
    } catch (e) {
      // /queue/ not available -- keep the last number.
    }
    try {
      const belt = await fetchBelt();         // the factory's belt speed is the truth: show it in the selector
      const sel = document.getElementById("opt-speed");
      if (belt && Array.isArray(belt.speeds) && sel && document.activeElement !== sel
          && belt.speeds.join() !== [...sel.options].map(o => o.value).join()) {
        sel.replaceChildren(...belt.speeds.map(n => new Option(n[0].toUpperCase() + n.slice(1), n)));
        sel.value = beltSpeed;
      }
      if (belt && belt.speed && sel && document.activeElement !== sel && sel.value !== belt.speed && [...sel.options].some(o => o.value === belt.speed)) sel.value = belt.speed;
      if (belt && belt.speed) beltSpeed = belt.speed;
    } catch (e) {
      // older factory without /belt/: the selector has no effect
    }
    const stations = [...new Set((stationsInfo || []).map(s => s.station))];
    updateFloor(orders || [], stationsInfo || []);
    renderQueue(lastQueue);
    renderAgents(lastQueue);
    renderTable(orders || [], stations, stationsInfo || []);
    try { 
      renderDashboard(orders || [], stations, stationsInfo || []); 
    } catch (e) { 
      console.error("dashboard failed", e); 
    }
  } catch (e) {
    console.error("poll failed", e);
  }
}

initControls();
requestAnimationFrame(stepSprites);
tick();
setInterval(tick, POLL_MS);