package skt;

import cartago.Artifact;
import cartago.OPERATION;
import cartago.OpFeedbackParam;
import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The end of the line. A skate that passed quality control is finished here, and it STAYS here: every finished SkateArtifact
 * is kept in a list (they are never disposed), so the finished orders of a run can still be looked up and focused.
 *
 *   skate_handler   finishOrder(id)                the order is done: summary, customer outcome, signal order_finished
 *   anyone          getFinishedSkates(out list)    every finished skate so far, as [OrderId, SkateArtifactName], oldest first
 *
 * Observable property: finished_count(N), the number of finished skates.
 */
public class FinishedStorage extends Artifact {

    /** Every order must pass one station of each type: the station types themselves. */
    static final List<String> REQUIRED_WORK_CENTERS = SkateArtifact.TYPES;
    static final long EXPEDITED_TARGET_MS = 5000;

    /** Every finished skate, in the order they were finished. */
    private final List<SkateArtifact> finished = Collections.synchronizedList(new ArrayList<>());

    void init() {
        defineObsProperty("finished_count", 0);
    }

    @OPERATION
    void finishOrder(int orderId) {
        String denied = OrgLedger.INSTANCE.check(getCurrentOpAgentId().getAgentName(), OrgLedger.FINISH_ORDER, orderId,
                "FinishedStorage.finishOrder");
        if (denied != null) { failed(denied); return; }
        SkateArtifact skate = FactoryState.INSTANCE.skate(orderId);
        if (skate == null) { failed("no_such_order:" + orderId); return; }
        // a skate only reaches Finished through the quality control box: quality_control has looked into the order and put all
        // its verdicts on the skate (QualityControlStation)
        if (!skate.isInspected()) { failed("not_inspected:" + orderId); return; }

        String endTime = Instant.now().toString();
        skate.markFinished(endTime);                       // the skate artifact records that it is done
        JSONObject order = skate.snapshot();               // read the finished state from a copy
        String startTime = order.getString("created_at");

        long cycleTimeMs = Instant.parse(endTime).toEpochMilli() - Instant.parse(startTime).toEpochMilli();
        // what the customer gets, judged once from the skate's own record (the stations kept it up to date)
        JSONObject outcome = CustomerModel.evaluate(order, cycleTimeMs);
        skate.setOutcome(outcome);

        JSONObject summary = buildWorkOrderSummary(order, startTime, endTime, cycleTimeMs, outcome);
        FactoryState.INSTANCE.appendWorkOrderSummary(summary);

        FactoryState.INSTANCE.appendEvent(new JSONObject()
                .put("event_type", "work_order_completed")
                .put("work_order_id", orderId)
                .put("cycle_time_ms", cycleTimeMs));

        CustomerModel.record(order.optString("client_name"), outcome.getBoolean("deadline_ok"), outcome.getBoolean("energy_ok"), outcome.getBoolean("content_ok"));
        finished.add(skate);                               // kept for the rest of the run
        getObsProperty("finished_count").updateValue(finished.size());
        signal("order_finished", orderId);
    }

    /** Every finished skate so far, oldest first: one [OrderId, SkateArtifactName] each. */
    @OPERATION
    void getFinishedSkates(OpFeedbackParam<Object[]> out) {
        List<Object[]> list = new ArrayList<>();
        synchronized (finished) {
            for (SkateArtifact s : finished) {
                JSONObject o = s.snapshot();
                list.add(new Object[]{o.getInt("id"), o.optString("skate_artifact")});
            }
        }
        out.set(list.toArray());
    }

    /** The finished skates themselves (for Java code in the same package, e.g. the HTTP server). */
    List<SkateArtifact> finishedSkates() {
        synchronized (finished) { return new ArrayList<>(finished); }
    }

    /**
     * The line written to work_orders.jsonl. Content, requirements, energy and route are read from the skate's record
     * (SkateArtifact.stationCompleted keeps them; Regulation and CustomerModel read the same fields), so the summary can
     * never disagree with what the GUI, the regimentation guard or the customer outcome say.
     */
    private JSONObject buildWorkOrderSummary(JSONObject order, String startTime, String endTime, long cycleTimeMs, JSONObject outcome) {
        JSONArray logs = order.getJSONArray("production_logs");
        Set<String> visitedWorkCenters = new LinkedHashSet<>();
        JSONArray operations = new JSONArray();
        for (int i = 0; i < logs.length(); i++) {
            JSONObject entry = logs.getJSONObject(i);
            if (!"COMPLETED".equals(entry.getString("new_status"))) continue;
            String workCenter = entry.getString("station");
            visitedWorkCenters.add(workCenter);
            JSONObject payload = entry.optJSONObject("data_payload");
            if (payload == null) payload = new JSONObject();
            operations.put(new JSONObject()
                    .put("work_center", workCenter)
                    .put("instance", payload.opt("instance"))
                    .put("speed", payload.opt("speed"))
                    .put("actual_torque", payload.opt("torque_applied"))
                    .put("actual_color", payload.opt("color_applied"))
                    .put("energy_used", payload.opt("energy_used"))
                    .put("quality_check_passed", payload.optBoolean("requirement_met", true))
                    .put("timestamp", entry.getString("timestamp")));
        }

        int targetTorque = order.getInt("torque_setting");
        // the order's own deadline is its target; the policy-wide value only for an order that has none
        long targetCycleTimeMs = order.optLong("deadline_ms", FactoryState.INSTANCE.maxDurationMs);

        JSONObject summary = new JSONObject();
        summary.put("work_order_id", order.getInt("id"));
        summary.put("customer_name", order.getString("client_name"));
        // what tells this order apart from orders with the same id in other runs (run_id/order_uid are added by FactoryState)
        summary.put("order_ref", order.optString("order_ref", order.getString("client_name")));
        summary.put("owner_agent", order.optString("owner_agent"));
        summary.put("skate_artifact", order.optString("skate_artifact"));
        summary.put("source", order.optString("source"));
        summary.put("front_wheel_color", order.getString("wheel_color_front"));
        summary.put("rear_wheel_color", order.getString("wheel_color_rear"));
        summary.put("target_torque", targetTorque);
        summary.put("deadline_ms", order.opt("deadline_ms"));
        summary.put("price", order.opt("price"));
        summary.put("focus", order.opt("focus"));
        summary.put("energy_budget", order.opt("energy_budget"));
        summary.put("energy_used", order.opt("energy_used"));
        summary.put("start_time", startTime);
        summary.put("end_time", endTime);
        summary.put("cycle_time_ms", cycleTimeMs);
        summary.put("work_centers_visited", new JSONArray(visitedWorkCenters));
        summary.put("required_work_centers", new JSONArray(REQUIRED_WORK_CENTERS));
        summary.put("high_priority_order", targetTorque > 60);
        summary.put("quality_compliance", new JSONObject()
                .put("routing_complete", SkateArtifact.missingStations(order).isEmpty())
                .put("cycle_time_within_target", cycleTimeMs <= targetCycleTimeMs)
                .put("cycle_time_within_expedited_target", cycleTimeMs <= EXPEDITED_TARGET_MS)
                .put("specification_met", order.optBoolean("content_ok", true))
                .put("quality_checks_passed", order.optBoolean("requirements_ok", true))
                .put("target_cycle_time_ms", targetCycleTimeMs));
        summary.put("inspection", order.optJSONObject("inspection"));    // quality_control's four verdicts
        summary.put("outcome", outcome);                                  // deadline_ok / energy_ok / content_ok
        summary.put("operations", operations);
        return summary;
    }
}
