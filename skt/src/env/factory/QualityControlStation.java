package skt;

import cartago.Artifact;
import cartago.INTERNAL_OPERATION;
import cartago.OPERATION;
import cartago.OpFeedbackParam;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The quality control box: the last place a skate visits before Finished. The skate rides here from its last station, and the
 * quality_control agent inspects it HERE: it looks into the order, decides whether the norms were kept and writes its four
 * verdicts on the skate. Only then may the skate go to Finished (finishOrder refuses a skate that was not inspected).
 *
 *   skate_handler   enter(orderId)             the skate is in the box; quality_control is told (signal)
 *   quality_control      getSkateRecord(id, ...)    reads the order of the skate in the box (and only of a skate in the box)
 *   quality_control      completeInspection(id)     it has written all four verdicts on the skate; the skate is released as soon
 *                                                    as it has been in the box for the inspection time
 *   skate_handler   isInspected(id, out)       asks whether it may go on
 *
 * The inspection time (config/factory.conf: "quality_control inspection_time(2000)", factory ms, default 2000)
 * is how long a skate stays in the box at least, so that the inspection is something that can be seen.
 *
 * Signal: inspection_requested(OrderId) when a skate enters the box (quality_control listens).
 * Observable property: in_quality_control(N), the number of skates in the box.
 */
public class QualityControlStation extends Artifact {

    private final Map<Integer, Long> inBox = new ConcurrentHashMap<>();     // orderId -> System.nanoTime() of its arrival
    private final Map<Integer, Long> arrivedAt = new ConcurrentHashMap<>(); // orderId -> wall clock ms of its arrival
    private long inspectionMs;                                              // real ms a skate stays in the box at least

    void init() {
        inspectionMs = FactoryConfig.ms(SimulationConfig.get().inspectionTime());
        defineObsProperty("in_quality_control", 0);
        log("quality control ready (inspection takes at least " + inspectionMs + " ms)");
    }

    private String caller() { return getCurrentOpAgentId().getAgentName(); }

    private void publishCount() { getObsProperty("in_quality_control").updateValue(inBox.size()); }

    /** The skate arrives in the box. Needs role order_builder and the skate must be the agent's own. */
    @OPERATION
    void enter(int orderId) {
        String denied = OrgLedger.INSTANCE.check(caller(), OrgLedger.ENTER_STATION, orderId, "QualityControlStation.enter");
        if (denied != null) { failed(denied); return; }
        SkateArtifact skate = FactoryState.INSTANCE.skate(orderId);
        if (skate == null) { failed("no_such_order:" + orderId); return; }
        if (skate.isInspected() || inBox.putIfAbsent(orderId, System.nanoTime()) != null) { failed("already_in_quality_control:" + orderId); return; }
        arrivedAt.put(orderId, System.currentTimeMillis());
        skate.enterInspection();
        publishCount();
        FactoryState.INSTANCE.appendEvent(new JSONObject().put("event_type", "inspection_started").put("work_order_id", orderId));
        signal("inspection_requested", orderId);
    }

    /**
     * quality_control says it is done: all four verdicts are on the skate. Needs role quality_inspector. The skate leaves the box
     * when it has been in it for the inspection time (immediately if it already has).
     */
    @OPERATION
    void completeInspection(int orderId) {
        String denied = OrgLedger.INSTANCE.check(caller(), OrgLedger.ASSERT_NORM_FACT, -1, "QualityControlStation.completeInspection");
        if (denied != null) { failed(denied); return; }
        Long arrived = inBox.get(orderId);
        if (arrived == null) { failed("not_in_quality_control:" + orderId); return; }
        SkateArtifact skate = FactoryState.INSTANCE.skate(orderId);
        if (skate == null) { failed("no_such_order:" + orderId); return; }
        int decided = skate.verdictCount();
        if (decided < SkateArtifact.NORMS.size()) { failed("verdicts_missing:" + decided + "_of_" + SkateArtifact.NORMS.size()); return; }
        long remaining = inspectionMs - (System.nanoTime() - arrived) / 1_000_000L;
        execInternalOp("release", orderId, Math.max(0L, remaining));
    }

    @INTERNAL_OPERATION
    void release(int orderId, long remainingMs) {
        if (remainingMs > 0) await_time(remainingMs);
        SkateArtifact skate = FactoryState.INSTANCE.skate(orderId);
        if (skate != null) skate.markInspected();
        inBox.remove(orderId);
        arrivedAt.remove(orderId);
        publishCount();
        FactoryState.INSTANCE.appendEvent(new JSONObject().put("event_type", "inspection_completed").put("work_order_id", orderId));
    }

    /**
     * quality_control inspects the skate that is in the box: everything it needs to decide the four norms, read from the skate's
     * own record. Needs role quality_inspector, and only works for a skate that is in the box now.
     *   Operations  one [Station, ColorApplied, TorqueApplied] per completed station pass, in the order they happened
     *   ElapsedMs   from the order's creation until the skate reached the box
     */
    @OPERATION
    void getSkateRecord(int orderId, OpFeedbackParam<String> skateName, OpFeedbackParam<String> owner,
                        OpFeedbackParam<String> client, OpFeedbackParam<String> front, OpFeedbackParam<String> rear,
                        OpFeedbackParam<Integer> torque, OpFeedbackParam<Long> deadlineMs, OpFeedbackParam<Object[]> operations,
                        OpFeedbackParam<Double> energyUsed, OpFeedbackParam<Double> energyBudget, OpFeedbackParam<Long> elapsedMs) {
        String denied = OrgLedger.INSTANCE.check(caller(), OrgLedger.ASSERT_NORM_FACT, -1, "QualityControlStation.getSkateRecord");
        if (denied != null) { failed(denied); return; }
        Long arrived = arrivedAt.get(orderId);
        if (arrived == null) { failed("not_in_quality_control:" + orderId); return; }
        SkateArtifact skate = FactoryState.INSTANCE.skate(orderId);
        if (skate == null) { failed("no_such_order:" + orderId); return; }
        JSONObject order = skate.snapshot();
        List<Object[]> ops = new ArrayList<>();
        JSONArray logs = order.getJSONArray("production_logs");
        for (int i = 0; i < logs.length(); i++) {
            JSONObject e = logs.getJSONObject(i);
            if (!"COMPLETED".equals(e.optString("new_status"))) continue;
            JSONObject pl = e.optJSONObject("data_payload");
            if (pl == null) pl = new JSONObject();
            ops.add(new Object[]{e.optString("station"), pl.optString("color_applied", "none"), pl.optInt("torque_applied", 0)});
        }
        skateName.set(order.optString("skate_artifact"));
        owner.set(order.optString("owner_agent"));
        client.set(order.optString("client_name"));
        front.set(order.optString("wheel_color_front"));
        rear.set(order.optString("wheel_color_rear"));
        torque.set(order.optInt("torque_setting"));
        deadlineMs.set(order.optLong("deadline_ms", FactoryState.INSTANCE.maxDurationMs));
        operations.set(ops.toArray());
        energyUsed.set(order.optDouble("energy_used", 0));
        energyBudget.set(order.optDouble("energy_budget", 0));
        elapsedMs.set(arrived - Instant.parse(order.getString("created_at")).toEpochMilli());
    }

    /** True once quality_control has inspected the skate and it may go on to Finished. */
    @OPERATION
    void isInspected(int orderId, OpFeedbackParam<Boolean> out) {
        SkateArtifact skate = FactoryState.INSTANCE.skate(orderId);
        out.set(skate != null && skate.isInspected());
    }
}