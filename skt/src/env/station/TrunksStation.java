package skt;

public class TrunksStation extends AbstractWorkstationArtifact {

    /** The usual way (see generated skt.jcm): the instance letter only; capacity and tuning come from config/factory.conf. */
    void init(String instanceId) {
        setup(instanceId, 1);
    }

    void init(String instanceId, int capacity) {
        setup(instanceId, capacity);
    }

    @Override
    protected int defaultMinMs() {
        return 3000;
    }

    @Override
    protected int defaultMaxMs() {
        return 8000;
    }

    @Override
    protected String stationName() {
        return "Trunks";
    }
}