package skt;

import cartago.Artifact;
import cartago.OPERATION;
import cartago.OpFeedbackParam;

/**
 * The factory-wide quality policy, observable by every agent that focuses it:
 *   policy(max_duration_ms, Ms)   fallback cycle-time target for an order without its own deadline (FactoryState.maxDurationMs)
 *   energy_budget(B)              fallback threshold of n_energy_budget (an order's own budget, from its price, wins)
 *   severity(S1,S2,S3,S4)         declared penalty per norm, in the order of SkateArtifact.NORMS; bigger = worse
 * Values come from config/factory.conf ("policy energy_budget(120) severity(100,100,100,100)").
 * Changing them needs the permission set_policy (org_manager, quality_inspector): a skate_handler must not be able to make
 * its own norms cheaper.
 */
public class QualityPolicy extends Artifact {

    void init() {
        defineObsProperty("policy", "max_duration_ms", FactoryState.INSTANCE.maxDurationMs);
        defineObsProperty("energy_budget", SimulationConfig.get().energyBudget());
        int[] sv = SimulationConfig.get().severity();
        defineObsProperty("severity", sv[0], sv[1], sv[2], sv[3]);
    }

    private boolean denied(String op) {
        String d = OrgLedger.INSTANCE.check(getCurrentOpAgentId().getAgentName(), OrgLedger.SET_POLICY, "QualityPolicy." + op);
        if (d != null) { failed(d); return true; }
        return false;
    }

    @OPERATION
    void setEnergyBudget(int newValue) {
        if (denied("setEnergyBudget")) return;
        getObsProperty("energy_budget").updateValue(newValue);
        signal("policy_changed", "energy_budget", newValue);
        log("policy updated: energy_budget = " + newValue);
    }

    @OPERATION
    void setSeverity(String normId, int penalty) {
        if (denied("setSeverity")) return;
        int idx = SkateArtifact.NORMS.indexOf(normId);
        if (idx < 0) { failed("unknown_norm:" + normId); return; }
        getObsProperty("severity").updateValue(idx, penalty);
        signal("policy_changed", "severity_" + normId, penalty);
    }

    @OPERATION
    void addSeverity(String normId, int delta) {
        if (denied("addSeverity")) return;
        int idx = SkateArtifact.NORMS.indexOf(normId);
        if (idx < 0) { failed("unknown_norm:" + normId); return; }
        int updated = (int) getObsProperty("severity").getValue(idx) + delta;
        getObsProperty("severity").updateValue(idx, updated);
        signal("policy_changed", "severity_" + normId, updated);
    }

    @OPERATION
    void getPolicy(String key, OpFeedbackParam<Object> value) {
        if (!"max_duration_ms".equals(key)) { failed("unknown_policy:" + key); return; }
        value.set(getObsProperty("policy").getValue(1));
    }

    /** Only max_duration_ms exists. It is the same value work_orders.jsonl and GET /policy/ use. */
    @OPERATION
    void setPolicy(String key, int newValue) {
        if (denied("setPolicy")) return;
        if (!"max_duration_ms".equals(key)) { failed("unknown_policy:" + key); return; }
        FactoryState.INSTANCE.maxDurationMs = newValue;
        getObsProperty("policy").updateValue(1, newValue);
        signal("policy_changed", key, newValue);
        log("policy updated: " + key + " = " + newValue);
    }
}
