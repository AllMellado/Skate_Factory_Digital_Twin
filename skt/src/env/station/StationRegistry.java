package skt;

import cartago.Artifact;
import cartago.OPERATION;
import cartago.OpFeedbackParam;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

public class StationRegistry extends Artifact {

    // Shared by every instance of this class on purpose: the stations are declared in the .jcm and JaCaMo creates artifacts in
    // no particular order, so a station registers itself when it is created (StationRegistry.register) whether or not the
    // registry artifact exists yet.
    private static final Map<String, List<String>> INSTANCES_BY_TYPE = new ConcurrentHashMap<>();

    void init() { }

    static void register(String stationType, String artifactName) {
        List<String> names = INSTANCES_BY_TYPE.computeIfAbsent(stationType, k -> new CopyOnWriteArrayList<>());
        if (!names.contains(artifactName)) names.add(artifactName);
    }


    @OPERATION
    void registerInstance(String stationType, String artifactName) {
        register(stationType, artifactName);
    }

    /** The artifact names of a type in alphabetical order (trunks_a, trunks_b, ...), whatever order they were created in. */
    @OPERATION
    void getInstances(String stationType, OpFeedbackParam<Object[]> namesOut) {
        List<String> sorted = new ArrayList<>(INSTANCES_BY_TYPE.getOrDefault(stationType, new ArrayList<>()));
        java.util.Collections.sort(sorted);
        namesOut.set(sorted.toArray());
    }
}