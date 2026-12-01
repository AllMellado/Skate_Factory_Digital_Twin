package skt;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Starts a simulation from one config file:  gradle run -Pconf=config/other.conf  (default config/factory.conf).
 *
 *   1. reads the file (SimulationConfig) and stops on an error;
 *   2. writes the JaCaMo project of that simulation to build/<file name>.jcm (the agents, how many, the artifacts);
 *   3. starts JaCaMo with it. The artifacts read their settings from the same file.
 *
 * "--dry" as an argument writes and prints the .jcm without starting the simulation.
 */
public final class SimulationLauncher {
    private SimulationLauncher() {}

    public static void main(String[] args) throws Exception {
        String conf = args.length > 0 && !args[0].startsWith("--") ? args[0] : System.getProperty("skt.config", SimulationConfig.DEFAULT_PATH);
        boolean checkOnly = List.of(args).contains("--dry");
        System.setProperty("skt.config", conf);

        SimulationConfig c = SimulationConfig.get();
        if (!c.errors().isEmpty()) {
            System.err.println("[config] " + conf + ": " + c.errors().size() + " error(s), the simulation does not start");
            System.exit(1);
        }
        String name = c.file.getFileName().toString().replaceFirst("\\.[^.]*$", "");
        Path jcm = Paths.get("build", name + ".jcm");
        Files.createDirectories(jcm.getParent());
        Files.writeString(jcm, jcm(c, conf));
        System.out.println("[config] " + conf + ": " + c.handlers() + " handler(s), " + c.stationNames().size() + " station(s), "
                + c.orders() + " order(s), time scale " + c.timescale() + (c.warnings() > 0 ? ", " + c.warnings() + " line(s) skipped" : "")
                + " -> " + jcm);
        if (checkOnly) {
            System.out.println(Files.readString(jcm));
            return;
        }
        jacamo.infra.JaCaMoLauncher.main(new String[]{jcm.toString()});
    }

    static String jcm(SimulationConfig c, String conf) {
        StringBuilder s = new StringBuilder();
        s.append("// GENERATED from ").append(conf).append(" by SimulationLauncher at every run: change that file, not this one.\n\n");
        s.append("mas skt {\n\n");
        s.append("    agent org_manager: org_manager.asl {\n        goals: start\n    }\n\n");
        s.append("    agent quality_control: quality_control.asl {\n        goals: start\n    }\n\n");
        s.append("    agent order_intake: order_intake.asl {\n        goals:   start\n");
        s.append("        beliefs: start_delay_ms(").append(c.orderStartDelay()).append(")\n    }\n\n");
        s.append("    agent order_creator: order_creator.asl {\n        goals:   start\n");
        s.append("        beliefs: total_orders(").append(c.orders()).append(")\n");
        s.append("                 start_delay_ms(").append(c.orderStartDelay()).append(")\n");
        s.append("                 possible_intervals_ms(").append(c.orderIntervals()).append(")\n");
        s.append("                 colors(").append(c.orderColors().stream().map(x -> "\"" + x + "\"").collect(Collectors.joining(", ", "[", "]"))).append(")\n");
        s.append("                 torque_options(").append(c.orderTorques()).append(")\n");
        s.append("                 deadline_options(").append(c.orderDeadlines()).append(")\n    }\n\n");
        s.append("    agent skate_handler: skate_handler.asl {\n        instances: ").append(c.handlers()).append("\n        goals:     start\n    }\n\n");
        for (String a : c.extraAgents()) s.append("    agent ").append(a).append("\n\n");

        s.append("    workspace main {\n        agents: *\n\n");
        s.append("        artifact storage_rack:             skt.StorageRack(").append(c.webPort()).append(")\n");
        s.append("        artifact finished_storage:         skt.FinishedStorage\n");
        s.append("        artifact quality_policy:           skt.QualityPolicy\n");
        s.append("        artifact order_queue:              skt.OrderQueue(\"skate_handler\")\n");
        s.append("        artifact order_gateway:            skt.OrderGateway\n");
        s.append("        artifact profile_advisor:          skt.ProfileAdvisor\n");
        s.append("        artifact quality_control_station:  skt.QualityControlStation\n");
        s.append("        artifact station_registry:         skt.StationRegistry\n");
        s.append("        artifact routing_rules:            skt.RoutingRules\n\n");
        for (String station : c.stationNames()) {
            String[] p = station.split("_", 2);
            String cls = Character.toUpperCase(p[0].charAt(0)) + p[0].substring(1) + "Station";
            s.append(String.format("        artifact %-25s skt.%s(\"%s\")%n", station + ":", cls, p[1].toUpperCase()));
        }
        s.append("    }\n\n");
        s.append("    platform: startWebMindInspector(\"false\")\n              startWebEnvInspector(\"false\")\n              startWebOrgInspector(\"false\")\n\n");
        s.append("    asl-path: \".\"\n              \"src/agt\"\n              \"src/agt/inc\"\n              \"src/test/agt\"\n              \"src/test/inc\"\n");
        s.append("              \"$jacamo/src/templates\"\n              \"$jacamo/test/jacamo/inc\"\n              \"$jason/test/jason/inc\"\n}\n");
        return s.toString();
    }
}