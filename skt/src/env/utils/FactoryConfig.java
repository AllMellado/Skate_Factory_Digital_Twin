package skt;

import java.util.Random;

/**
 * Run-wide settings, from config/factory.conf (SimulationConfig; -Dskt.timescale, -Dskt.seed, -Dskt.belt still win):
 *   timescale N   all factory durations (dwell, processing, norm windows, customer deadlines, time between random orders)
 *                 are divided by N. The model is unchanged; only the time unit shrinks.
 *   belt speed    how long a skate rides the conveyor between two station types. "off" = no travel time. The GUI can
 *                 change it while the factory runs.
 *   seed S        makes the exogenous randomness (processing times, faults, degradation, speed choice) a pure function of
 *                 S and of what is being drawn for (order, station, pass), so it does not depend on thread scheduling.
 *                 "seed off" = unseeded.
 */
public final class FactoryConfig {
    private FactoryConfig() {}

    public static final double SCALE = SimulationConfig.get().timescale();
    public static final boolean SEEDED = SimulationConfig.get().seed() != null;
    public static final long SEED = SEEDED ? SimulationConfig.get().seed() : 0L;

    /** Real milliseconds for a duration expressed in factory milliseconds. */
    public static int ms(int factoryMs) { return (int) Math.max(1, Math.round(factoryMs / SCALE)); }

    // ---- conveyor: a skate rides from one station type to the next (Empty -> first station, last station -> Finished).
    // A ride takes  stubs + columns * perColumn  factory milliseconds: the two short belt branches into and out of a
    // station-type rectangle, plus the time to pass every column on the way. Like every duration it is divided by the time scale.
    // The speeds below are the built-in ones; config/factory.conf ("belt <name> <ms per column> <ms stubs>") may change them or add
    // more, and "belt speed <name>" there says which one the factory starts with.
    private static final java.util.Map<String, int[]> BELT = new java.util.LinkedHashMap<>();
    static {
        BELT.put("slow",   new int[]{1800, 1200});     // { ms per column, ms for the two stubs }
        BELT.put("normal", new int[]{1100, 700});
        BELT.put("fast",   new int[]{600, 400});
        BELT.putAll(SimulationConfig.get().belt());
        BELT.put("off", new int[]{0, 0});
    }
    private static volatile String beltSpeed = initialBeltSpeed();

    private static String initialBeltSpeed() {
        String[] candidates = {SimulationConfig.get().beltSpeed(), "slow"};
        for (String c : candidates) if (c != null && BELT.containsKey(c)) return c;
        return "slow";
    }

    public static String beltSpeed() { return beltSpeed; }

    /** The names of the belt speeds the GUI may choose (all but "off"). */
    public static java.util.List<String> beltSpeeds() {
        return BELT.keySet().stream().filter(n -> !n.equals("off")).toList();
    }

    /** Sets the belt speed ("slow", "normal", "fast" or "off"); false when the name is unknown. */
    public static boolean setBeltSpeed(String name) {
        if (name == null || !BELT.containsKey(name)) return false;
        beltSpeed = name;
        return true;
    }

    /** Real milliseconds a ride across this many columns takes at the current belt speed (0 = no travel time). */
    public static int beltMs(int columns) {
        int[] t = BELT.get(beltSpeed);
        int factoryMs = t[1] + Math.max(0, columns) * t[0];
        return t[0] == 0 ? 0 : ms(factoryMs);
    }

    /** Factory milliseconds for a real duration (inverse of ms). */
    public static double factoryMs(double realMs) { return realMs * SCALE; }

    /** Random source for one specific purpose; reproducible when seeded. */
    public static Random rng(Object... key) {
        if (!SEEDED) return new Random();
        long h = SEED * 0x9E3779B97F4A7C15L + 0x7F4A7C15L;
        for (Object k : key) {
            for (char c : String.valueOf(k).toCharArray()) h = (h ^ c) * 0x100000001B3L;
            h ^= (h >>> 29); h *= 0xBF58476D1CE4E5B9L; h ^= (h >>> 32);
        }
        return new Random(h);
    }
}
