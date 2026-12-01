package skt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The whole simulation, read once from one plain text file: config/factory.conf. Another file is another simulation:
 * gradle run -Pconf=config/other.conf (SimulationLauncher reads it, writes the .jcm from it and starts JaCaMo; the artifacts
 * read the same file through this class: -Dskt.config=path).
 *
 * The file says how many handlers and stations there are, what every station is like, how the orders, the conveyor and the
 * quality policy behave and how the run is set up. See config/factory.conf for every line, with its default value.
 *
 * A comment starts with a # that is not the start of a colour like #4da3ff. A line with a mistake is reported with its line
 * number and skipped (the default stays). A mistake that leaves no factory to run (no station of a type, no handler) is an
 * error: SimulationLauncher does not start.
 *
 * System properties still win over the file, for scripts that run many simulations: -Dskt.timescale, -Dskt.seed, -Dskt.belt,
 * -Dskt.orders, -Dskt.profile.
 */
final class SimulationConfig {

    static final String DEFAULT_PATH = "config/factory.conf";
    static final List<String> STATION_TYPES = List.of("trunks", "wheels", "torque", "optional");
    static final List<String> PROFILES = List.of("random", "static", "derived", "learned");

    /** The settings of a station and how many numbers each takes. */
    private static final Map<String, Integer> STATION_SETTINGS = Map.of(
            "capacity", 1, "proc_time", 2, "energy", 1, "fault", 1, "req_pass", 1,
            "degrade", 1, "enter_dwell", 1, "exit_dwell", 1);
    private static final Map<String, Integer> QC_SETTINGS = Map.of("inspection_time", 1);
    private static final Map<String, Integer> POLICY_SETTINGS = Map.of("energy_budget", 1, "severity", 4);

    private static final Pattern COMMENT = Pattern.compile("#(?![0-9a-fA-F]{6}(?![0-9a-fA-F]))");
    private static final Pattern SETTING = Pattern.compile("([a-z_]+)\\(([^)]*)\\)");
    private static final Pattern STATION_NAME = Pattern.compile("(trunks|wheels|torque|optional)_([a-z][a-z0-9]*)");
    private static SimulationConfig instance;

    final Path file;
    private final List<String> errors = new ArrayList<>();
    private int warnings = 0;

    // run
    private double timescale = 1;
    private Long seed = null;
    private String profile = "learned";
    private int webPort = 8088;
    // orders
    private int orders = 100;
    private int orderStartDelay = 500;
    private List<Integer> orderIntervals = List.of(2500, 5000, 10000, 15000, 20000);
    private List<String> orderColors = List.of("White", "Blue", "Green", "Orange");
    private List<Integer> orderTorques = List.of(20, 30, 40, 50, 60, 70, 80, 90);
    private List<Integer> orderDeadlines = List.of(20000, 40000, 60000, 80000, 100000);
    // handlers
    private int handlers = 6;
    private final List<String> handlerColors = new ArrayList<>();
    // stations, in the order of the file
    private final Map<String, Map<String, double[]>> stations = new LinkedHashMap<>();
    private Map<String, double[]> qualityControl = new HashMap<>();
    private Map<String, double[]> policy = new HashMap<>();
    // extra agents (name.asl), e.g. a test agent
    private final List<String> extraAgents = new ArrayList<>();
    // conveyor
    private final Map<String, int[]> belt = new LinkedHashMap<>();
    private String beltSpeed = null;

    static synchronized SimulationConfig get() {
        if (instance == null) instance = new SimulationConfig(Paths.get(System.getProperty("skt.config", DEFAULT_PATH)));
        return instance;
    }

    SimulationConfig(Path file) {
        this.file = file;
        List<String> lines;
        try {
            lines = Files.readAllLines(file);
        } catch (IOException e) {
            errors.add("cannot read " + file.toAbsolutePath());
            System.err.println("[config] ERROR: cannot read " + file.toAbsolutePath() + " - everything keeps its built-in default");
            return;
        }
        for (int i = 0; i < lines.size(); i++) parse(i + 1, lines.get(i));
        for (String type : STATION_TYPES)
            if (stations.keySet().stream().noneMatch(n -> n.startsWith(type + "_")))
                errors.add("no " + type + " station: add a line like  station " + type + "_a  ...  (every order needs one)");
        if (handlers < 1) errors.add("handlers must be 1 or more");
        if (orderIntervals.isEmpty() || orderColors.isEmpty() || orderTorques.isEmpty() || orderDeadlines.isEmpty())
            errors.add("order_intervals, order_colors, order_torques and order_deadlines need at least one value each");
        for (String e : errors) System.err.println("[config] ERROR: " + e);
    }

    private void parse(int no, String raw) {
        Matcher comment = COMMENT.matcher(raw);
        String line = (comment.find() ? raw.substring(0, comment.start()) : raw).trim();
        if (line.isEmpty()) return;
        String[] w = line.split("\\s+");
        String key = w[0], rest = line.substring(key.length()).trim();
        List<String> values = rest.isEmpty() ? List.of() : List.of(rest.split("\\s+"));
        try {
            switch (key) {
                case "timescale" -> {
                    double t = Double.parseDouble(one(no, values));
                    if (t > 0) timescale = t; else warn(no, "timescale must be above 0");
                }
                case "seed" -> {
                    String s = one(no, values);
                    seed = s.equals("off") ? null : Long.parseLong(s);
                }
                case "profile" -> {
                    String p = one(no, values);
                    if (PROFILES.contains(p)) profile = p; else warn(no, "profile is one of " + PROFILES);
                }
                case "web_port" -> webPort = Integer.parseInt(one(no, values));
                case "orders" -> orders = Math.max(0, Integer.parseInt(one(no, values)));
                case "order_start_delay" -> orderStartDelay = Math.max(0, Integer.parseInt(one(no, values)));
                case "order_intervals" -> orderIntervals = numbers(values);
                case "order_torques" -> orderTorques = numbers(values);
                case "order_deadlines" -> orderDeadlines = numbers(values);
                case "order_colors" -> {
                    for (String c : values)
                        if (!c.matches("[A-Za-z][A-Za-z0-9_]*")) { warn(no, "a colour name is one word: " + c); return; }
                    orderColors = values;
                }
                case "handlers" -> handlers = Integer.parseInt(one(no, values));
                case "handler_colors" -> {
                    for (String c : values) {
                        if (!c.matches("#[0-9a-fA-F]{6}")) { warn(no, "'" + c + "' is not a colour like #4da3ff"); continue; }
                        if (isGreenOrRed(c)) { warn(no, c + " is (nearly) green or red: those are reserved for the result of a finished skate"); continue; }
                        handlerColors.add(c.toLowerCase());
                    }
                }
                case "station" -> {
                    if (values.isEmpty()) { warn(no, "station <name> <settings>"); return; }
                    String name = values.get(0);
                    if (!STATION_NAME.matcher(name).matches()) {
                        warn(no, "a station is named <type>_<instance>, type one of " + STATION_TYPES + ", instance a lowercase letter, then letters or digits (trunks_a, wheels_b2): " + name);
                        return;
                    }
                    if (stations.containsKey(name)) { warn(no, name + " is declared twice"); return; }
                    stations.put(name, settings(no, rest.substring(name.length()), STATION_SETTINGS));
                }
                case "agent" -> {
                    String a = one(no, values);
                    if (!a.matches("[a-z][A-Za-z0-9_]*")) { warn(no, "an agent name starts with a lowercase letter: " + a); return; }
                    if (!extraAgents.contains(a)) extraAgents.add(a);
                }
                case "quality_control" -> qualityControl = settings(no, rest, QC_SETTINGS);
                case "policy" -> policy = settings(no, rest, POLICY_SETTINGS);
                case "belt" -> {
                    if (values.size() == 2 && values.get(0).equals("speed")) beltSpeed = values.get(1);
                    else if (values.size() == 3) belt.put(values.get(0), new int[]{Integer.parseInt(values.get(1)), Integer.parseInt(values.get(2))});
                    else warn(no, "belt <name> <ms per column> <ms for the stubs>   or   belt speed <name>");
                }
                default -> warn(no, "not understood: " + line);
            }
        } catch (NumberFormatException e) {
            warn(no, "a number is not a number: " + line);
        } catch (IllegalArgumentException e) {
            warn(no, e.getMessage());
        }
    }

    private static String one(int no, List<String> values) {
        if (values.size() != 1) throw new IllegalArgumentException("takes exactly one value");
        return values.get(0);
    }

    private static List<Integer> numbers(List<String> values) {
        List<Integer> out = new ArrayList<>();
        for (String v : values) out.add(Integer.parseInt(v));
        return List.copyOf(out);
    }

    private Map<String, double[]> settings(int no, String text, Map<String, Integer> allowed) {
        Map<String, double[]> out = new HashMap<>();
        Matcher m = SETTING.matcher(text);
        int found = 0;
        while (m.find()) {
            found++;
            String name = m.group(1);
            Integer arity = allowed.get(name);
            if (arity == null) { warn(no, "unknown setting '" + name + "' (known: " + allowed.keySet() + ")"); continue; }
            String[] parts = m.group(2).trim().split("\\s*,\\s*");
            if (parts.length != arity) { warn(no, name + " takes " + arity + " number(s)"); continue; }
            double[] v = new double[arity];
            try {
                for (int k = 0; k < arity; k++) v[k] = Double.parseDouble(parts[k]);
            } catch (NumberFormatException e) { warn(no, name + ": a number is not a number"); continue; }
            out.put(name, v);
        }
        if (found == 0 && !text.isBlank()) warn(no, "no setting like name(value) found");
        return out;
    }

    private void warn(int no, String what) {
        warnings++;
        System.err.println("[config] " + file.getFileName() + " line " + no + ": " + what + " (skipped)");
    }

    // ------------------------------------------------------------------------------------------------- the values

    List<String> errors() { return errors; }
    int warnings() { return warnings; }

    private static String prop(String name) { String v = System.getProperty(name); return v == null || v.isBlank() ? null : v.trim(); }

    double timescale() { return prop("skt.timescale") != null ? Double.parseDouble(prop("skt.timescale")) : timescale; }

    /** The seed of the run, or null for an unseeded run. */
    Long seed() { return prop("skt.seed") != null ? Long.valueOf(prop("skt.seed")) : seed; }

    String profile() { return prop("skt.profile") != null ? prop("skt.profile") : profile; }
    int webPort() { return webPort; }

    int orders() { return prop("skt.orders") != null ? Integer.parseInt(prop("skt.orders")) : orders; }
    int orderStartDelay() { return orderStartDelay; }
    List<Integer> orderIntervals() { return orderIntervals; }
    List<String> orderColors() { return orderColors; }
    List<Integer> orderTorques() { return orderTorques; }
    List<Integer> orderDeadlines() { return orderDeadlines; }

    int handlers() { return handlers; }

    /** Extra agents the file adds (each runs <name>.asl). */
    List<String> extraAgents() { return extraAgents; }

    /** The handler colours of the file (possibly none: then the built-in ones are used). */
    List<String> handlerColors() { return handlerColors; }

    /** The station artifacts (trunks_a, ...) in the order of the file. */
    List<String> stationNames() { return List.copyOf(stations.keySet()); }

    /** The settings of one station artifact, by setting name. Empty (never null) when the file says nothing about it. */
    Map<String, double[]> station(String artifactName) { return stations.getOrDefault(artifactName, Map.of()); }

    /** How long a skate stays in the quality control box at least (factory ms). */
    int inspectionTime() { double[] v = qualityControl.get("inspection_time"); return v == null ? 2000 : (int) v[0]; }

    /** Threshold of norm n_energy_budget. */
    int energyBudget() { double[] v = policy.get("energy_budget"); return v == null ? 120 : (int) v[0]; }

    /** Penalty of each norm: n_complete_assembly, n_max_duration, n_content_correct, n_energy_budget. */
    int[] severity() {
        double[] v = policy.get("severity");
        return v == null ? new int[]{100, 100, 100, 100} : new int[]{(int) v[0], (int) v[1], (int) v[2], (int) v[3]};
    }

    /** Conveyor speeds of the file: name -> { ms per column, ms for the stubs }. */
    Map<String, int[]> belt() { return belt; }

    /** The belt speed to start with (-Dskt.belt wins), or null. */
    String beltSpeed() { return prop("skt.belt") != null ? prop("skt.belt") : beltSpeed; }

    /**
     * Is this colour green or red enough to be mistaken for the result of a finished skate (bright green = all norms kept,
     * bright red = a violation)? Greys and pale colours are not: only a clearly coloured hue in the green or red range is.
     */
    static boolean isGreenOrRed(String hex) {
        int r = Integer.parseInt(hex.substring(1, 3), 16), g = Integer.parseInt(hex.substring(3, 5), 16), b = Integer.parseInt(hex.substring(5, 7), 16);
        double max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b));
        if (max == 0 || (max - min) / max < 0.35) return false;                     // too grey to be called a colour
        double d = max - min, h;
        if (max == r) h = 60 * (((g - b) / d) % 6);
        else if (max == g) h = 60 * ((b - r) / d + 2);
        else h = 60 * ((r - g) / d + 4);
        if (h < 0) h += 360;
        return (h >= 85 && h <= 170) || h <= 20 || h >= 340;
    }
}