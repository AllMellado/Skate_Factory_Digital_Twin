package skt;

import cartago.Artifact;
import cartago.OPERATION;
import cartago.OpFeedbackParam;
import cartago.ObsProperty;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The state of ONE skateboard order, kept for as long as the order lives.
 *
 * A skateboard agent makes one of these for every order it takes from the order queue (makeArtifact), opens it with
 * the customer's specification and then walks it through the stations. The stations change it as the skate passes
 * through them; the quality_control agent writes its verdicts on it once the order is finished.
 *
 *   attribute            who changes it
 *   -------------------  ----------------------------------------------------------------------
 *   specification        open()                       (skateboard agent, needs role order_builder)
 *   current station,
 *   production log,
 *   parts, applied
 *   values, energy,
 *   content_ok           stationStarted/Completed()   (the station artifacts, never an agent)
 *   finished, outcome    markFinished/setOutcome()    (FinishedStorage)
 *   inspection           setVerdict()                 (quality_control, needs role quality_inspector)
 *
 * The JSON object is the same one FactoryState publishes as GET /orders/ (always served as a copy, see snapshot()).
 * Observable properties (skate_*) give a focusing agent a live view of the same state:
 *   the order      skate_customer, skate_order_ref, skate_front_color, skate_rear_color, skate_torque, skate_deadline_ms,
 *                  skate_price, skate_energy_budget, skate_source, skate_focus(Time,Energy,Quality), skate_owner   (fixed)
 *   its progress   skate_stage, skate_station, skate_visited, skate_energy, skate_content_ok, skate_requirements_ok,
 *                  skate_applied(Front,Rear,Torque)                                                      (stations update them)
 *   its maker      skate_handler_color   the colour of the skate_handler that made it (the GUI paints the skate with it)
 *   the box        skate_inspected       true once quality_control has inspected it in the quality control box
 *   the verdicts   skate_verdict(Norm, Result), one per norm quality_control has decided
 *
 * Locking: stateLock guards the JSON and is never held while taking a CArtAgO lock, so a station thread, an agent
 * operation and the HTTP thread cannot deadlock. Observable properties are pushed after stateLock is released.
 */
public class SkateArtifact extends Artifact {

    /** The norms quality_control gives a verdict on. */
    static final List<String> NORMS = List.of("n_complete_assembly", "n_max_duration", "n_content_correct", "n_energy_budget");

    static final String STAGE_EMPTY = "empty", STAGE_LINE = "in_line", STAGE_INSPECTION = "inspection", STAGE_FINISHED = "finished";

    /** The station types from left to right on the conveyor (Empty is to the left of the first, Finished to the right of the last). */
    static final List<String> TYPES = List.of("Trunks", "Wheels", "Torque", "Optional");

    private final ReentrantLock stateLock = new ReentrantLock();
    private JSONObject state;          // null until open()
    private int orderId = -1;
    private int passes = 0;            // completed station passes
    private boolean released = false;  // StorageRack has announced this skate
    private long transitStart = 0;     // System.nanoTime() when the current conveyor ride began (0 = not riding)
    private int transitSeq = 0;        // number of rides so far (the GUI tells one ride from the next by it)

    void init() { }

    private String caller() { return getCurrentOpAgentId().getAgentName(); }

    // ------------------------------------------------------------------------------------------------ agent side

    /**
     * Opens the order: takes over the id the order got in the queue, records the specification and the customer's terms, and from now on the skate
     * exists (it appears in the Empty box of the GUI). Needs role order_builder and an order claimed from OrderQueue.
     * energyBudgetOut: the order's energy budget, derived from its price.
     */
    @OPERATION
    void open(String clientName, String colorFront, String colorRear, int torqueSetting, int deadlineMs,
              String source, double wTime, double wEnergy, double wQuality, double price, String ticket,
              OpFeedbackParam<Integer> orderIdOut, OpFeedbackParam<Double> energyBudgetOut) {
        String owner = caller();
        String denied = OrgLedger.INSTANCE.check(owner, OrgLedger.START_ORDER, -1, "SkateArtifact.open");
        if (denied != null) { failed(denied); return; }

        int id;
        double budget = CustomerModel.energyBudget(price);
        stateLock.lock();
        try {
            if (state != null) { failed("skate_already_open"); return; }
            // a skate can only be made for an order this agent took from the queue, and it must be that very order
            int[] claimedId = new int[1];
            String mismatch = OrderQueue.consumeClaim(owner, clientName, colorFront, colorRear, torqueSetting, deadlineMs,
                    wTime, wEnergy, wQuality, price, source, ticket, claimedId);
            if (mismatch != null) { failed(OrgLedger.INSTANCE.deny(owner, OrgLedger.START_ORDER, "SkateArtifact.open", mismatch)); return; }
            String ref = clientName;                                   // "customer#ref" names one order of a customer
            JSONObject o = FactoryState.INSTANCE.newOrder(claimedId[0], CustomerModel.identity(clientName), colorFront, colorRear, torqueSetting);
            id = o.getInt("id");
            o.put("order_ref", ref);
            o.put("deadline_ms", deadlineMs);
            o.put("owner_agent", owner);
            o.put("skate_artifact", getId().getName());
            o.put("handler_color", OrderQueue.colorOf(owner));
            o.put("price", price);
            o.put("energy_budget", budget);
            o.put("source", source);
            o.put("focus", new JSONObject().put("time", wTime).put("energy", wEnergy).put("quality", wQuality));
            // current attributes of the skate (the stations keep them up to date)
            o.put("stage", STAGE_EMPTY);
            o.put("parts", new JSONArray());
            o.put("applied", new JSONObject().put("front", JSONObject.NULL).put("rear", JSONObject.NULL).put("torque", JSONObject.NULL));
            o.put("energy_used", 0.0);
            o.put("content_ok", true);
            o.put("requirements_ok", true);
            o.put("inspection", new JSONObject());                    // filled by quality_control; empty = not decided yet
            o.put("inspected", false);                                // true once quality_control has finished inspecting it
            state = o;
            orderId = id;
            FactoryState.INSTANCE.publishSkate(id, o, this);          // visible to the rest of the factory from here on
        } finally {
            stateLock.unlock();
        }

        defineObsProperty("skate_order", id);
        defineObsProperty("skate_stage", STAGE_EMPTY);
        defineObsProperty("skate_station", "none");
        defineObsProperty("skate_visited", "");
        defineObsProperty("skate_energy", 0.0);
        defineObsProperty("skate_content_ok", true);
        // The specification of the order: fixed for the life of the skate, so any agent that focuses it can read it as a belief
        // (skate_front_color(Blue), skate_torque(40), ...) without parsing the order JSON.
        defineObsProperty("skate_customer", CustomerModel.identity(clientName));
        defineObsProperty("skate_order_ref", clientName);
        defineObsProperty("skate_front_color", colorFront);
        defineObsProperty("skate_rear_color", colorRear);
        defineObsProperty("skate_torque", torqueSetting);
        defineObsProperty("skate_deadline_ms", deadlineMs);
        defineObsProperty("skate_price", price);
        defineObsProperty("skate_energy_budget", budget);
        defineObsProperty("skate_source", source);
        defineObsProperty("skate_focus", wTime, wEnergy, wQuality);
        defineObsProperty("skate_owner", owner);
        // What the stations have done to it so far (they update these): "none" and 0 until a value has been applied.
        defineObsProperty("skate_applied", "none", "none", 0);
        defineObsProperty("skate_requirements_ok", true);
        defineObsProperty("skate_handler_color", OrderQueue.colorOf(owner));
        defineObsProperty("skate_inspected", false);

        if (ticket != null && !ticket.isEmpty()) {                     // a web order: its ticket now follows this order
            WebOrderApi.Ticket t = WebOrderApi.TICKETS.get(ticket);
            if (t != null) t.orderId = id;
        }
        orderIdOut.set(id);
        energyBudgetOut.set(budget);
    }

    /** quality_control: its verdict on one norm of this order, "ok" or "violation". Set once, never changed. */
    @OPERATION
    void setVerdict(String norm, String result) {
        String denied = OrgLedger.INSTANCE.check(caller(), OrgLedger.ASSERT_NORM_FACT, -1, "SkateArtifact.setVerdict");
        if (denied != null) { failed(denied); return; }
        if (!NORMS.contains(norm)) { failed("unknown_norm:" + norm); return; }
        if (!"ok".equals(result) && !"violation".equals(result)) { failed("invalid_verdict:" + result); return; }
        int id;
        stateLock.lock();
        try {
            if (state == null) { failed("skate_not_open"); return; }
            JSONObject inspection = state.getJSONObject("inspection");
            if (inspection.has(norm)) { failed("verdict_already_set:" + norm); return; }
            inspection.put(norm, result);
            id = orderId;
        } finally {
            stateLock.unlock();
        }
        defineObsProperty("skate_verdict", norm, result);
        FactoryState.INSTANCE.appendEvent(new JSONObject().put("event_type", "inspection_verdict")
                .put("work_order_id", id).put("norm", norm).put("result", result).put("by", caller()));
    }

    /**
     * The skate rides the conveyor to the next station type ("Trunks" ... "Optional") or to "Finished". The ride takes as long
     * as the factory's belt speed says for the number of columns it crosses; the skate artifact records it (the GUI draws exactly
     * that ride) and returns the time, which the agent then waits before it enters the station / finishes the order.
     * Needs role order_builder and the skate must be the agent's own. msOut = 0 when the belt is switched off.
     */
    @OPERATION
    void startTransit(String to, OpFeedbackParam<Integer> msOut) {
        boolean finish = "Finished".equals(to), gate = "QualityControl".equals(to);
        if (!finish && !gate && !TYPES.contains(to)) { failed("unknown_destination:" + to); return; }
        int id;
        stateLock.lock();
        try { id = orderId; } finally { stateLock.unlock(); }
        if (id < 0) { failed("skate_not_open"); return; }
        String denied = OrgLedger.INSTANCE.check(caller(), OrgLedger.ENTER_STATION, id, "SkateArtifact.startTransit");
        if (denied != null) { failed(denied); return; }
        int ms;
        stateLock.lock();
        try {
            if (finish && !state.optBoolean("inspected", false)) { failed("not_inspected"); return; }   // only via quality control
            // where the ride starts: the storage rack, a station, or the quality control box (it is above Finished: same column)
            String from = STAGE_INSPECTION.equals(state.optString("stage")) ? "QualityControl"
                    : state.isNull("current_station") ? "StorageRack" : state.getString("current_station");
            int fromCol = "StorageRack".equals(from) ? -1 : "QualityControl".equals(from) ? TYPES.size() : TYPES.indexOf(from);
            int toCol = (finish || gate) ? TYPES.size() : TYPES.indexOf(to);
            ms = FactoryConfig.beltMs(Math.abs(toCol - fromCol));
            if (ms > 0) {
                state.put("transit", new JSONObject().put("from", from).put("to", to).put("duration_ms", ms).put("seq", ++transitSeq));
                transitStart = System.nanoTime();
            } else {
                state.remove("transit");
                transitStart = 0;
            }
        } finally {
            stateLock.unlock();
        }
        msOut.set(ms);
    }

    // ------------------------------------------------------------------------------------- factory side (not operations)
    // Called by the station artifacts and FinishedStorage on their own threads. They are plain methods on purpose: an
    // agent cannot invoke them, so only the factory itself can change what a skate has been through.

    /**
     * The station types an order still lacks: those with no COMPLETED pass in its production log. The one definition of
     * "assembly complete" (FinishedStorage's summary and Regulation's regimentation guard both use it).
     */
    static java.util.Set<String> missingStations(JSONObject order) {
        java.util.Set<String> missing = new java.util.LinkedHashSet<>(TYPES);
        if (order == null) return missing;
        JSONArray logs = order.getJSONArray("production_logs");
        for (int i = 0; i < logs.length(); i++) {
            JSONObject e = logs.getJSONObject(i);
            if ("COMPLETED".equals(e.optString("new_status"))) missing.remove(e.optString("station"));
        }
        return missing;
    }

    /** A copy of the whole state, safe to read and to serialise while stations keep working. */
    JSONObject snapshot() {
        stateLock.lock();
        try {
            JSONObject copy = new JSONObject(state.toString());
            if (transitStart != 0 && copy.has("transit"))      // how far the ride has got: the GUI continues from there
                copy.getJSONObject("transit").put("elapsed_ms", (System.nanoTime() - transitStart) / 1_000_000L);
            return copy;
        } finally { stateLock.unlock(); }
    }

    /** The skate has arrived (a station took it into its queue, or it is finished): the ride is over. */
    void clearTransit() {
        stateLock.lock();
        try { state.remove("transit"); transitStart = 0; } finally { stateLock.unlock(); }
    }

    int logCount() {
        stateLock.lock();
        try { return state.getJSONArray("production_logs").length(); } finally { stateLock.unlock(); }
    }

    String orderRef() {
        stateLock.lock();
        try { return state.optString("order_ref", String.valueOf(orderId)); } finally { stateLock.unlock(); }
    }

    /** Is this order owned by `agent` and not finished yet? (org_manager asks before it takes a role back) */
    boolean isOpenFor(String agent) {
        stateLock.lock();
        try { return state != null && agent.equals(state.optString("owner_agent", "")) && state.isNull("finished_at"); }
        finally { stateLock.unlock(); }
    }

    /** The agent that owns this order while it is not finished, otherwise null (for the "who is doing what" view of GET /queue/). */
    String openOwner() {
        stateLock.lock();
        try { return state != null && state.isNull("finished_at") ? state.optString("owner_agent", null) : null; }
        finally { stateLock.unlock(); }
    }

    int id() {
        stateLock.lock();
        try { return orderId; } finally { stateLock.unlock(); }
    }
    
    /** The skate is in the quality control box: it waits there until quality_control has inspected it. */
    void enterInspection() {
        stateLock.lock();
        try {
            state.put("stage", STAGE_INSPECTION);
            state.remove("transit");
            transitStart = 0;
        } finally {
            stateLock.unlock();
        }
        pushObs(STAGE_INSPECTION, "QualityControl", null, null, null, null, null);
    }

    /** quality_control has finished inspecting this skate (it has all its verdicts): it may go to Finished now. */
    void markInspected() {
        stateLock.lock();
        try { state.put("inspected", true); } finally { stateLock.unlock(); }
        beginExtSession();
        try { set("skate_inspected", true); } finally { endExtSession(); }
    }

    boolean isInspected() {
        stateLock.lock();
        try { return state.optBoolean("inspected", false); } finally { stateLock.unlock(); }
    }

    /** How many of the norms quality_control has decided so far. */
    int verdictCount() {
        stateLock.lock();
        try { return state.getJSONObject("inspection").length(); } finally { stateLock.unlock(); }
    }

    /** True the first time only: StorageRack announces the skate to the factory exactly once. */
    boolean markReleased() {
        stateLock.lock();
        try { boolean first = !released; released = true; return first; } finally { stateLock.unlock(); }
    }

    /** The skate got a table at a station: it is now in the line. */
    void stationStarted(String station, String table, String instance, long waitMs) {
        String visited;
        stateLock.lock();
        try {
            JSONObject start = new JSONObject().put("queue_wait_ms", waitMs).put("table_id", table).put("instance", instance);
            FactoryState.INSTANCE.appendLog(orderId, station, state.getString("station_status"), "IN_PROGRESS", "Assembly started", start);
            state.put("station_status", "IN_PROGRESS");
            state.put("current_station", station);
            state.put("current_table", table);
            state.put("stage", STAGE_LINE);
            visited = visitedLabels();
        } finally {
            stateLock.unlock();
        }
        pushObs(STAGE_LINE, station, visited, null, null, null, null);
    }

    /** A station finished its pass: log it and update what the skate now has (part, applied values, energy, content). */
    void stationCompleted(String station, JSONObject payload) {
        double energy;
        boolean contentOk, requirementsOk;
        String visited;
        Object[] appliedNow;
        stateLock.lock();
        try {
            FactoryState.INSTANCE.appendLog(orderId, station, "IN_PROGRESS", "COMPLETED", "Assembly completed", payload);
            state.put("station_status", "PENDING");

            JSONArray parts = state.getJSONArray("parts");
            boolean known = false;
            for (int i = 0; i < parts.length(); i++) if (station.equals(parts.getString(i))) known = true;
            if (!known) parts.put(station);

            // the first pass fits the front wheels, later ones the rear (same rule quality_control and CustomerModel use)
            String expectedColor = passes == 0 ? state.getString("wheel_color_front") : state.getString("wheel_color_rear");
            JSONObject applied = state.getJSONObject("applied");
            if (payload.has("color_applied")) applied.put(passes == 0 ? "front" : "rear", payload.get("color_applied"));
            if (payload.has("torque_applied")) applied.put("torque", payload.get("torque_applied"));
            if (payload.has("torque_applied") && payload.getInt("torque_applied") != state.getInt("torque_setting")) state.put("content_ok", false);
            if (payload.has("color_applied") && !expectedColor.equals(payload.getString("color_applied"))) state.put("content_ok", false);
            if (!payload.optBoolean("requirement_met", true)) state.put("requirements_ok", false);
            state.put("energy_used", Math.round((state.getDouble("energy_used") + payload.optDouble("energy_used", 0)) * 10) / 10.0);
            passes++;

            energy = state.getDouble("energy_used");
            contentOk = state.getBoolean("content_ok");
            requirementsOk = state.getBoolean("requirements_ok");
            JSONObject ap = state.getJSONObject("applied");
            appliedNow = new Object[]{ap.isNull("front") ? "none" : ap.getString("front"),
                                   ap.isNull("rear") ? "none" : ap.getString("rear"),
                                   ap.isNull("torque") ? 0 : ap.getInt("torque")};
            visited = visitedLabels();
        } finally {
            stateLock.unlock();
        }
        pushObs(null, null, visited, energy, contentOk, requirementsOk, appliedNow);
    }

    /** FinishedStorage: the order is complete. */
    void markFinished(String finishedAt) {
        stateLock.lock();
        try {
            state.put("station_status", "COMPLETED");
            state.put("finished_at", finishedAt);
            state.put("stage", STAGE_FINISHED);
            state.remove("transit"); transitStart = 0;
        } finally {
            stateLock.unlock();
        }
        pushObs(STAGE_FINISHED, "finished", null, null, null, null, null);
    }

    void setOutcome(JSONObject outcome) {
        stateLock.lock();
        try { state.put("outcome", outcome); } finally { stateLock.unlock(); }
    }

    // the stations the skate has completed, in order, e.g. "Trunks,Wheels" (stateLock held)
    private String visitedLabels() {
        StringBuilder sb = new StringBuilder();
        JSONArray logs = state.getJSONArray("production_logs");
        String last = null;
        for (int i = 0; i < logs.length(); i++) {
            JSONObject l = logs.getJSONObject(i);
            if (!"COMPLETED".equals(l.optString("new_status"))) continue;
            String s = l.optString("station");
            if (s.equals(last)) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(s);
            last = s;
        }
        return sb.toString();
    }

    /**
     * Observable properties are only touched from inside this artifact's own session: another thread has to open an
     * "external session" first (CArtAgO's way for threads that are not an operation), which also publishes the change
     * to every agent focusing this skate when it ends. Null arguments leave a property as it is.
     */
    private void pushObs(String stage, String station, String visited, Double energy, Boolean contentOk,
                         Boolean requirementsOk, Object[] applied) {
        beginExtSession();
        try {
            set("skate_stage", stage);
            set("skate_station", station);
            set("skate_visited", visited);
            set("skate_energy", energy);
            set("skate_content_ok", contentOk);
            set("skate_requirements_ok", requirementsOk);
            if (applied != null) { ObsProperty p = getObsProperty("skate_applied"); if (p != null) p.updateValues(applied); }
        } finally {
            endExtSession();
        }
    }

    private void set(String name, Object value) {
        if (value == null) return;
        ObsProperty p = getObsProperty(name);
        if (p != null) p.updateValue(value);
    }
}