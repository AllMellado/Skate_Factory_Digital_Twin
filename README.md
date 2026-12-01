# Skateboard Factory

A multi-agent simulation of a small skateboard factory, built with [JaCaMo](https://jacamo-lang.github.io/)
(Jason agents, CArtAgO artifacts and a Moise organisation with NPL norms).

Each skateboard is its own agent. It travels through four stations (Trunks, Wheels, Torque and Optional),
chooses where to go next based on deadline, energy and quality, and is checked at the end against a set of norms.
Norm violations are detected and sanctioned. A web page shows the factory floor live.

- **Config:** everything about a run lives in `skt/config/factory.conf` (orders, handlers, stations, belt, policy). `SimulationLauncher` turns it into `build/factory.jcm` at every run, so don't edit the .jcm.
- **Run:** `gradle run` from `skt/`. GUI and API are at `http://localhost:8088`.
- **Logs:** `skt/factory-archive/` gets one line per event (`production_events.jsonl`) and one summary per finished order (`work_orders.jsonl`).

An order comes in through order\_creator, or from the website via OrderGateway and order\_intake, and waits in OrderQueue. A skate\_handler claims it, opens a SkateArtifact, and drives it through one instance of each workstation, then the QC box and FinishedStorage. quality\_control only checks the skate that is in the QC box and never moves it. FinishedStorage keeps every finished SkateArtifact in a list instead of deleting it.

## Agents

Each agent holds exactly one Moise role, which `org_manager` hands out. The role is what the artifacts check before they allow an operation.

| Agent (file) | Role | What it does |
| --- | --- | --- |
| `org_manager.asl` | org\_manager | Builds the organisation at startup: the `factory_org` ledger, the Moise group, and the `factory_norms` board. Gives staff their roles. Gives a handler `order_builder` once it has claimed an order (`admit_worker`), and takes the role back when `order_finished` fires. Opens one Moise scheme per order (`order_<id>`) and runs the obligation clock: 120 s to build, 30 s to inspect. |
| `order_creator.asl` | intake\_clerk | The random customers. Every 2.5 to 20 s it calls `submitOrder` on `order_queue`, up to `orders N` from the config. |
| `order_intake.asl` | intake\_clerk | The web customers. It takes HTTP orders from `order_gateway`, gets a focus profile from `profile_advisor` if the customer gave none, then calls `submitOrder` on `order_queue`. |
| `skate_handler.asl` | order\_builder (for one order at a time) | The builders, a fixed pool (`handlers 6`). Each takes an order, makes its `SkateArtifact`, and picks every next station instance by scoring norm risk (deadline, energy, content). It then rides the belt, enters the station, waits for the result, and finally goes through QC and Finished. `inc/skate_focus.asl` handles focus weights; `inc/shortcut.asl` handles finishing and skipping Optional. |
| `quality_control.asl` | quality\_inspector | Follows every order through the station signals: path, energy, and content. When a skate enters the QC box, it decides 4 verdicts and writes them on the skate with `setVerdict`, then calls `completeInspection`. After finish, it asserts the norm facts on `factory_norms`, and the sanctions follow from those. |

## Artifacts

The `.jcm` declares the factory artifacts at startup. `org_manager` creates the org artifacts, and each handler creates one `SkateArtifact` per order.

**Order flow**

| Artifact (class) | What it does | Key ops / signals |
| --- | --- | --- |
| `OrderGateway` | Inbox for web orders that `WebOrderApi` accepted over HTTP. | `takeWebOrder` |
| `ProfileAdvisor` | Gives a web order with no focus a time/energy/quality profile, based on price, deadline and (in learned mode) the customer's history (`CustomerModel`). | `advise` |
| `OrderQueue` | The single queue of orders and the handler pool. Clerks submit orders; handlers join the pool, claim an order, or abandon one. It holds the **claim** that `org_manager` checks before admission. | `submitOrder`, `joinPool`, `takeOrder`, `abandonOrder`, `holdsClaim`; obs `pending_orders` |
| `SkateArtifact` | **The order itself.** It holds the spec, stage, current station, visited path, energy, applied colours and torque, verdicts and outcome. Only the stations and storages can change its progress. | `open`, `startTransit`, `setVerdict`; obs `skate_*` (e.g. `skate_stage`, `skate_visited`, `skate_energy`, `skate_verdict`) |
| `StorageRack` | Where blank skates wait. `releaseSkate` announces a new order to the whole factory. It also runs the HTTP server on port 8088 (GUI, `/api`, JSON endpoints). | `releaseSkate`; signals `skate_created`, `order_created`, `order_registered`, `order_terms` |
| `trunks_*`, `wheels_*`, `torque_*`, `optional_*` (`*Station`, base `AbstractWorkstationArtifact`) | The workstations. Each instance has its own time, energy, fault and degradation settings. They process the skate and write the results onto it. | `enter`, `exit`, `getEstimate`, `getStatus`; signals `station_started`, `station_done`, `station_ready_to_exit` |
| `station_registry` / `routing_rules` | Which instances exist for each station type, and the required predecessors (none set by default, so any order works). | `getInstances`, `getRequiredPredecessors` |
| `QualityControlStation` | The QC box before Finished. The skate waits there until all 4 verdicts are on it and at least `inspection_time` has passed. | `enter`, `completeInspection`, `isInspected`; signal `inspection_requested` |
| `FinishedStorage` | The end of the line. It refuses skates that QC hasn't inspected. It writes the work-order summary and the customer outcome. | `finishOrder`; signal `order_finished` |
| `QualityPolicy` | The norm thresholds: default energy budget and severity for each norm. | obs `energy_budget`, `severity` |

**Organisation** (created by `org_manager`)

| Artifact (class) | What it does |
| --- | --- |
| `FactoryOrg`, backed by `OrgLedger` | Role authorisations, who owns which order, and the append-only audit trail (`GET /org/`). Every guarded op calls `OrgLedger.check`. |
| `SecureOrgBoard` / `SecureGroupBoard` / `SecureSchemeBoard` | Moise boards for the spec, the group, and each order's scheme, guarded so only authorised agents can adopt roles or commit to missions. |
| `SecureNormativeBoard` | The NPL norm engine, loaded from `factory-os.npl`. QC asserts facts on it, and it emits obligations and sanctions. |

## Order lifecycle

<img width="733" height="466" alt="skt_exec" src="https://github.com/user-attachments/assets/eac0f23c-2f0e-4529-a271-be62982f6381" />

## Where to get what info

For a running factory, the `SkateArtifact` (live via `GET /orders/`) is the single place to read an order. After a run, read `factory-archive/`.

| I want… | Live (while running) | In an agent | After the run (`factory-archive/`) |
| --- | --- | --- | --- |
| Spec: customer, colours, torque | `GET /orders/` → `client_name`, `wheel_color_*`, `torque_setting` | focus the skate → `skate_customer`, `skate_front_color`, `skate_torque` | `work_orders.jsonl` and `work_order_released` → customer, colours, target torque |
| Deadline, price, focus | `/orders/` → `deadline_ms`, `price`, `focus` | `skate_deadline_ms`, `skate_price`, `skate_focus` | **not logged** |
| Energy budget | `/orders/` → `energy_budget` | `skate_energy_budget`; signal `order_terms` from `storage_rack` | **not logged** |
| Who is building it | `/orders/` → `owner_agent`, `handler_color`; `GET /api/orders/{ticket}` → `agent` | `skate_owner`; `orderOwner` on `factory_org` | `work_order_assigned` → `assigned_agent`; `work_order_released` → `owner_agent` |
| Where it is now | `/orders/` → `stage` (empty / in\_line / inspection / finished), `current_station`, `transit` | `skate_stage`, `skate_station` | — |
| Path taken | `/orders/` → `parts` / `production_logs` | `skate_visited` | `work_orders.jsonl` → `work_centers_visited`, `operations`; `operation_started` → station instance |
| What each station applied | `/orders/` → `applied` | `skate_applied`; signal `station_done` | `work_orders.jsonl` → `operations[]` (`actual_torque`, `actual_color`, `quality_check_passed`) |
| Energy used | `/orders/` → `energy_used` | `skate_energy` | **not logged** |
| QC verdicts (4 norms) | `/orders/` → `inspection` | `skate_verdict(Norm, Result)` | `inspection_verdict` events only (not in `work_orders.jsonl`) |
| Customer outcome | `/orders/` → `outcome` | — | `work_orders.jsonl` → `quality_compliance`, `cycle_time_ms` (the deadline/energy outcome itself is **not logged**) |
| Web ticket status | `GET /api/orders/{ticket}` → queued / admitted / in\_production / finished / rejected | — | `web_order_received` event |
| Queue length | `GET /queue/` | `pending_orders` on `order_queue` | `work_order_queued` → `pending` |
| Station status / degradation | `GET /stations/` | `getStatus`, `getEstimate` | `station_degraded` / `station_recovered` events |
| Roles, obligations, denied access | `GET /org/` (audit trail and `consistent` check) | `hasRole` on `factory_org` | `role_*`, `obligation_*`, `access_denied` events |
| Fines, sanctions, shortcuts | `GET /regulation/` | `fine`, `compliance` on `regulation` | `factory-archive/regulation-<v>.xml` |

**Event log keys:** every line in `production_events.jsonl` has an `event_type`, a `recorded_at` timestamp, and (with the logging patch) the `run_id` and `run_started_at` of the run that wrote it. Lines about an order also carry `work_order_id`, plus `order_uid`, `customer_name`, `order_ref`, `order_queued_at` and `source`. **To follow one order, filter on `order_uid`** (`run_id#work_order_id`): `work_order_id` alone repeats, because both files are appended to across runs and the id restarts at 1 every run. Lines written before the patch have no `run_id`; for those, filter on the id *and* a `recorded_at` window.

**Agent console:** the handlers print why they chose each station (risk percentages, next best option), and QC prints each order's path and verdict. This is the fastest way to see *why* something happened.

### What the log files actually contain

Checked against the archive in the V6 zip (`skt/factory-archive/`: 553 work orders, about 11,400 events).

**Added by the logging patch** (`FactoryState.appendEvent` / `appendWorkOrderSummary`, so every writer gets it):

- every line in both files: `run_id` (`run-<UTC start>-<4 hex>`) and `run_started_at`
- every line about an order: `order_uid`, `customer_name` (without `#ref`), `order_ref` (as submitted), `order_queued_at`, `source`, and `ticket` for web orders
- `work_orders.jsonl` also gets `recorded_at`, `owner_agent` and `skate_artifact`
- a `run_started` event is the first line each run writes, and `work_order_abandoned` now carries `work_order_id`

The table below lists the fields from before the patch, as found in the old archive.

| Record | Fields per order |
| --- | --- |
| `work_order_queued` | `work_order_id`, `customer_name`, `source`, `assigned_agent` (still "unassigned"), `pending` |
| `work_order_assigned` | `work_order_id`, `assigned_agent` |
| `work_order_released` | `work_order_id`, `customer_name`, `front_wheel_color`, `rear_wheel_color`, `target_torque`, `source`, `owner_agent` |
| `operation_started` | `work_order_id`, `work_center`, `resource_id` (e.g. "Wheels A #1") |
| `inspection_started` / `inspection_completed` | `work_order_id` |
| `inspection_verdict` | `work_order_id`, `norm`, `result` (ok / violation), `by` |
| `work_order_completed` | `work_order_id`, `cycle_time_ms` |
| `work_order_abandoned` | `agent`, `customer_name`, `reason` (no order id before the patch) |
| `work_orders.jsonl` (one per finished order) | `work_order_id`, `customer_name`, colours, `target_torque`, `start_time`, `end_time`, `cycle_time_ms`, `work_centers_visited`, `required_work_centers`, `high_priority_order`, `operations[]`, `quality_compliance` |
