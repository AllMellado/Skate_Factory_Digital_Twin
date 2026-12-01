package skt;

import cartago.Artifact;
import cartago.OPERATION;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.Executors;

/**
 * The storage rack: where the blank skates wait. A skate_handler that takes an order writes its specification on the top
 * skate of the rack (SkateArtifact.open, the skate gets the handler's colour) and releases it into the line (releaseSkate).
 * It is also the front door of the factory: the HTTP server the GUI and the website use (port 8088).
 */
public class StorageRack extends Artifact {

    private HttpServer http;

    void init(int httpPort) {
        startHttp(httpPort);
        log("Factory running: http://localhost:" + httpPort);
    }

    /**
     * A skateboard agent has opened the skate of its order (SkateArtifact.open) and now releases it into the line.
     * The skate already exists (and is shown in the Empty box); this announces it to the rest of the factory:
     * quality_control and org_manager learn about the order from the signals below.
     * Needs role order_builder, and only the owner of the order can release it.
     */
    @OPERATION
    void releaseSkate(int orderId) {
        String owner = getCurrentOpAgentId().getAgentName();
        String denied = OrgLedger.INSTANCE.check(owner, OrgLedger.START_ORDER, orderId, "StorageRack.releaseSkate");
        if (denied != null) { failed(denied); return; }
        SkateArtifact skate = FactoryState.INSTANCE.skate(orderId);
        if (skate == null) { failed("no_such_skate:" + orderId); return; }
        if (!skate.markReleased()) { failed("skate_already_released:" + orderId); return; }
        JSONObject o = skate.snapshot();
        String clientName = o.getString("client_name"), colorFront = o.getString("wheel_color_front"), colorRear = o.getString("wheel_color_rear");
        int torqueSetting = o.getInt("torque_setting"), deadlineMs = o.getInt("deadline_ms");
        String source = o.getString("source");
        signal("skate_created", orderId, o.getString("skate_artifact"));
        signal("order_created", orderId, clientName, colorFront, colorRear, torqueSetting, deadlineMs);
        signal("order_registered", orderId, owner, source);
        signal("order_terms", orderId, o.getDouble("price"), o.getDouble("energy_budget"));
        FactoryState.INSTANCE.appendEvent(new JSONObject()
                .put("event_type", "work_order_released")
                .put("work_order_id", orderId)
                .put("customer_name", clientName)
                .put("front_wheel_color", colorFront)
                .put("rear_wheel_color", colorRear)
                .put("target_torque", torqueSetting)
                .put("owner_agent", owner)
                .put("source", source));
    }

    private void startHttp(int port) {
        try {
            http = HttpServer.create(new InetSocketAddress(port), 0);
            http.createContext("/orders/", ex -> sendJson(ex, FactoryState.INSTANCE.ordersJson().toString()));
            http.createContext("/stations/", ex -> sendJson(ex, FactoryState.INSTANCE.stationsJson().toString()));
            http.createContext("/policy/", ex -> {
                JSONObject p = new JSONObject();
                p.put("max_duration_ms", FactoryState.INSTANCE.maxDurationMs);
                p.put("energy_budget", SimulationConfig.get().energyBudget());
                p.put("time_scale", FactoryConfig.SCALE);
                sendJson(ex, p.toString());
            });
            http.createContext("/queue/", ex -> sendJson(ex, OrderQueue.statusJson().toString()));
            http.createContext("/belt/", ex -> {          // GET: the belt speed and the speeds there are;  GET/POST /belt/?speed=<name> : change it
                String q = ex.getRequestURI().getQuery();
                if (q != null && q.startsWith("speed=")) FactoryConfig.setBeltSpeed(q.substring(6));
                sendJson(ex, new JSONObject().put("speed", FactoryConfig.beltSpeed()).put("speeds", FactoryConfig.beltSpeeds()).toString());
            });
            http.createContext("/org/", ex -> sendJson(ex, OrgLedger.INSTANCE.toJson().toString()));
            http.createContext("/api/", WebOrderApi::handle);   // website integration, see WebOrderApi
            http.createContext("/", this::serveStatic);
            http.setExecutor(Executors.newCachedThreadPool());
            http.start();
        } catch (IOException e) {
            failed("http_server_error: " + e.getMessage());
        }
    }

    private void sendJson(HttpExchange ex, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.getResponseHeaders().add("Cache-Control", "no-store");
        ex.getResponseHeaders().add("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }

    private void serveStatic(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if (path.equals("/")) path = "/index.html";
        Path root = Paths.get("../UI/gui").toAbsolutePath().normalize();
        Path file = root.resolve("." + path).normalize();
        // the server is reachable from a website now: never serve outside the UI folder
        if (!file.startsWith(root) || !Files.isRegularFile(file)) { ex.sendResponseHeaders(404, -1); return; }
        byte[] bytes = Files.readAllBytes(file);
        String contentType = path.endsWith(".html") ? "text/html"
                : path.endsWith(".js") ? "application/javascript"
                : path.endsWith(".css") ? "text/css"
                : "application/octet-stream";
        ex.getResponseHeaders().add("Content-Type", contentType);
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }
}