package skt;

public class WheelsStation extends AbstractWorkstationArtifact {

    /** The usual way (see generated skt.jcm): the instance letter only; capacity and tuning come from config/factory.conf. */
    void init(String instanceId) {
        setup(instanceId, 1);
    }

    void init(String instanceId, int capacity) {
        setup(instanceId, capacity);
    }
    @Override
    protected String stationName() {
        return "Wheels";
    }

    @Override
    protected int defaultMinMs() {
        return 3000;
    }

    @Override
    protected int defaultMaxMs() {
        return 4000;
    }

    @Override
    protected double defaultFaultProbability() {
        return 0.25;
    }
}