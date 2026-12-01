package skt;

public class OptionalStation extends AbstractWorkstationArtifact {

    /** The usual way (the generated .jcm): the instance letter only; capacity and tuning come from config/factory.conf. */
    void init(String instanceId) {
        setup(instanceId, 1);
    }

    void init(String instanceId, int capacity) {
        setup(instanceId, capacity);
    }

    @Override
    protected String stationName() {
        return "Optional";
    }

    @Override
    protected int defaultMinMs() {
        return 3000;
    }

    @Override
    protected int defaultMaxMs() {
        return 5000;
    }

    @Override
    protected double defaultFaultProbability() {
        return 0.05;
    }

    @Override
    protected boolean computeRequirementMet() {
        return rnd.nextDouble() < 0.98;
    }
}