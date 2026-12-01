package skt;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

final class FactoryState {

    static final FactoryState INSTANCE = new FactoryState();
    private FactoryState() {}

    private static final Path ARCHIVE_DIR = Paths.get("factory-archive");
    private static final Path EVENTS_LOG = ARCHIVE_DIR.resolve("production_events.jsonl");
    private static final Path WORK_ORDERS_LOG = ARCHIVE_DIR.resolve("work_orders.jsonl");

    static {
        try { Files.createDirectories(ARCHIVE_DIR); } catch (IOException ignored) { }
    }

    /** Live order state; every JSONObject here is owned by exactly one SkateArtifact (see skates). */
    final Map<Integer, JSONObject> orders = new ConcurrentHashMap<>();
    /** One SkateArtifact per order: the artifact is the only writer of its order's state. */
    final Map<Integer, SkateArtifact> skates = new ConcurrentHashMap<>();
    final AtomicInteger orderIdSeq = new AtomicInteger(1);
    final AtomicInteger logIdSeq = new AtomicInteger(1);
    final Map<String, AbstractWorkstationArtifact> stations = new ConcurrentHashMap<>();
    volatile int maxDurationMs = 20000;

    /**
     * Identifies this run of the factory in the archive. Order ids restart at 1 every run while the .jsonl files keep growing,
     * so a work_order_id alone is ambiguous: run_id + work_order_id (= order_uid) names exactly one order.
     */
    final Instant runStartedAt = Instant.now();
    final String runId = "run-" + java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(java.time.ZoneOffset.UTC).format(runStartedAt)
            + "-" + String.format("%04x", new java.util.Random().nextInt(0x10000));
    private boolean runStartLogged = false;

    /** What identifies an order from the moment it is queued (customer, time), so every event about it can carry it. */
    private final Map<Integer, JSONObject> orderIdentity = new ConcurrentHashMap<>();

    /** The unique key of an order across all runs in the archive. */
    String orderUid(int orderId) { return runId + "#" + orderId; }

    /** Called when an order enters the queue: from now on every event with its work_order_id is tagged with this. */
    void registerOrderIdentity(int orderId, String customer, String source, String ticket) {
        JSONObject idn = new JSONObject();
        idn.put("order_uid", orderUid(orderId));
        idn.put("customer_name", CustomerModel.identity(customer));   // same form as in work_orders.jsonl
        idn.put("order_ref", customer);                                   // "customer#ref" when the customer gave a reference
        idn.put("order_queued_at", Instant.now().toString());
        idn.put("source", source);
        if (ticket != null && !ticket.isEmpty()) idn.put("ticket", ticket);
        orderIdentity.put(orderId, idn);
    }

    /** The identity recorded at queue time (order_uid, customer_name, order_queued_at, source, ticket); empty if unknown. */
    JSONObject orderIdentity(int orderId) {
        JSONObject idn = orderIdentity.get(orderId);
        return idn == null ? new JSONObject().put("order_uid", orderUid(orderId)) : new JSONObject(idn.toString());
    }

    void registerStation(String name, AbstractWorkstationArtifact ws) {
        stations.put(name, ws);
    }

    /** An order gets its id when it enters the order queue; its skate keeps that id (the GUI shows it in the queue). */
    int nextOrderId() { return orderIdSeq.getAndIncrement(); }

    /** Builds the (not yet visible) state of the order with this id. SkateArtifact fills it and then publishes it. */
    JSONObject newOrder(int id, String clientName, String colorFront, String colorRear, int torqueSetting) {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("client_name", clientName);
        o.put("priority", 1);
        o.put("wheel_color_front", colorFront);
        o.put("wheel_color_rear", colorRear);
        o.put("torque_setting", torqueSetting);
        o.put("current_station", JSONObject.NULL);
        o.put("station_status", "PENDING");
        o.put("created_at", Instant.now().toString());
        o.put("finished_at", JSONObject.NULL);
        o.put("production_logs", new JSONArray());
        return o;
    }
    /** From here on the order exists for the rest of the factory (stations, GUI, ledger). */
    void publishSkate(int id, JSONObject state, SkateArtifact skate) {
        orders.put(id, state);
        skates.put(id, skate);
    }

    SkateArtifact skate(int orderId) { return skates.get(orderId); }

    void appendLog(int orderId, String station, String prev, String next, String result, JSONObject payload) {
        JSONObject order = orders.get(orderId);
        if (order == null) return;
        JSONObject entry = new JSONObject();
        entry.put("id", logIdSeq.getAndIncrement());
        entry.put("order_id", orderId);
        entry.put("station", station);
        entry.put("operator_name", "SimOperator");
        entry.put("previous_status", prev);
        entry.put("new_status", next);
        entry.put("result", result);
        entry.put("data_payload", payload);
        entry.put("timestamp", Instant.now().toString());
        order.getJSONArray("production_logs").put(entry);
    }

    JSONArray ordersJson() {
        JSONArray arr = new JSONArray();
        for (Map.Entry<Integer, JSONObject> e : orders.entrySet()) {
            SkateArtifact skate = skates.get(e.getKey());
            arr.put(skate != null ? skate.snapshot() : e.getValue());   // a copy made while no station is writing
        }
        return arr;
    }

    JSONArray stationsJson() {
        JSONArray arr = new JSONArray();
        new TreeMap<>(stations).forEach((name, ws) -> arr.put(ws.toStatusJson()));
        return arr;
    }

    synchronized void appendEvent(JSONObject event) {
        logRunStart();
        event.put("recorded_at", Instant.now().toString());
        tag(event);
        appendLine(EVENTS_LOG, event.toString());
    }

    synchronized void appendWorkOrderSummary(JSONObject summary) {
        logRunStart();
        summary.put("recorded_at", Instant.now().toString());
        tag(summary);
        appendLine(WORK_ORDERS_LOG, summary.toString());
    }

    /** Every line gets the run; a line about an order also gets the order's unique key, customer and queue time. */
    private void tag(JSONObject line) {
        line.put("run_id", runId);
        line.put("run_started_at", runStartedAt.toString());
        int orderId = line.optInt("work_order_id", line.optInt("order", -1));
        if (orderId < 0) return;
        JSONObject idn = orderIdentity(orderId);
        for (String k : idn.keySet()) if (!line.has(k)) line.put(k, idn.get(k));
    }

    /** The first line a run writes to the events log marks where that run starts. */
    private void logRunStart() {
        if (runStartLogged) return;
        runStartLogged = true;
        JSONObject start = new JSONObject()
                .put("event_type", "run_started")
                .put("run_id", runId)
                .put("run_started_at", runStartedAt.toString())
                .put("recorded_at", Instant.now().toString());
        appendLine(EVENTS_LOG, start.toString());
    }

    private void appendLine(Path path, String json) {
        try (PrintWriter pw = new PrintWriter(new FileWriter(path.toFile(), true))) {
            pw.println(json);
        } catch (IOException e) {
            System.err.println("archive_write_failed: " + e.getMessage());
        }
    }
}