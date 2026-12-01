package skt;

import cartago.Artifact;
import cartago.OPERATION;
import cartago.OpFeedbackParam;

import org.json.JSONObject;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Orders waiting for a skateboard agent.
 *
 *   intake clerks (order_creator, order_intake)  submitOrder()      put a new order in the queue
 *   a skate_handler                         joinPool()         becomes a member of the pool (its name must match); it gets
 *                                                                   its colour, the colour its skates are painted with
 *   a member of the pool                         takeOrder()        waits for the next order and CLAIMS it
 *   org_manager                                  holdsClaim()       admission only for an agent that really holds a claim
 *   SkateArtifact.open()                         consumeClaim()     the claim is used up when the skate is opened;
 *                                                                   the skate must match the order that was claimed
 *
 * The number of orders still waiting is the number shown on the left of the Empty box (GET /queue/).
 *
 * Every order has an assigned agent: "unassigned" when it is created (submitOrder), the name of the skate_handler that
 * claims it (takeOrder). GET /queue/ lists it per order ("orders"), and both moments are in the event log.
 */
public class OrderQueue extends Artifact {

    static final String UNASSIGNED = "unassigned";

    static final class Order {
        int id;
        String ticket = "", customer, front, rear, source;
        String assignedAgent = UNASSIGNED;     // the skate_handler that took the order; "unassigned" until then
        int torque, deadlineMs;
        double wTime, wEnergy, wQuality, price;
    }

    static final int MAX_PENDING = 1000;
    static final BlockingQueue<Order> PENDING = new LinkedBlockingQueue<>(MAX_PENDING);
    private static final Set<String> WORKERS = ConcurrentHashMap.newKeySet();
    private static final Map<String, Order> CLAIMS = new ConcurrentHashMap<>();
    private static final AtomicInteger SUBMITTED = new AtomicInteger(), TAKEN = new AtomicInteger();

    // The pool: "handlers 6" in config/factory.conf makes skate_handler1 .. skate_handler6 (the generated .jcm declares
    // them), and this artifact is created with the prefix ("skt.OrderQueue(\"skate_handler\")"). Only an agent called
    // prefix + number can join the pool.
    private static volatile String workerPrefix = "skate_handler";

    // Each handler has a colour, taken from this list by its number (skate_handler1 = the first, and round again after the last).
    // config/factory.conf may replace the list (handler_colors); bright green and bright red are never in it: those two show the
    // result of a finished skate.
    static final List<String> DEFAULT_COLORS = List.of("#4da3ff", "#ff9f43", "#b57bff", "#3de0e0", "#ffd93d", "#ff6bd6", "#8d9bff", "#c8a46a");
    private static final Map<String, String> COLORS = new ConcurrentHashMap<>();

    static List<String> palette() {
        List<String> configured = SimulationConfig.get().handlerColors();
        return configured.isEmpty() ? DEFAULT_COLORS : configured;
    }

    /** The colour of a pool agent (grey for anyone who is not in the pool). */
    static String colorOf(String agent) { return COLORS.getOrDefault(agent, "#9aa0a6"); }

    void init() { init(workerPrefix); }

    void init(String prefix) {
        workerPrefix = prefix;
        defineObsProperty("pending_orders", 0);
       log("order queue ready (pool agents: " + prefix + "<number>)");
    }

    private String caller() { return getCurrentOpAgentId().getAgentName(); }

    private void publishPending() { getObsProperty("pending_orders").updateValue(PENDING.size()); }

    // ------------------------------------------------------------------------------------------------ intake clerks

    @OPERATION
    void submitOrder(String customer, String front, String rear, int torque, int deadlineMs,
                     double wTime, double wEnergy, double wQuality, double price, String source, String ticket) {
        String denied = OrgLedger.INSTANCE.check(caller(), OrgLedger.SUBMIT_ORDER, -1, "OrderQueue.submitOrder");
        if (denied != null) { failed(denied); return; }
        if (customer == null || customer.isBlank()) { failed("invalid_customer"); return; }
        if (!WebOrderApi.COLORS.contains(front) || !WebOrderApi.COLORS.contains(rear)) { failed("invalid_color"); return; }
        if (!WebOrderApi.TORQUES.contains(torque)) { failed("invalid_torque"); return; }
        Order o = new Order();
        o.ticket = ticket == null ? "" : ticket;
        o.customer = customer; o.front = front; o.rear = rear; o.torque = torque; o.deadlineMs = deadlineMs;
        o.wTime = wTime; o.wEnergy = wEnergy; o.wQuality = wQuality; o.price = price;
        o.source = source == null || source.isBlank() ? "creator" : source;
        o.id = FactoryState.INSTANCE.nextOrderId();
        if (!PENDING.offer(o)) { failed("order_queue_full"); return; }
        SUBMITTED.incrementAndGet();
        publishPending();
        FactoryState.INSTANCE.registerOrderIdentity(o.id, customer, o.source, o.ticket);
        FactoryState.INSTANCE.appendEvent(new JSONObject().put("event_type", "work_order_queued")
                .put("work_order_id", o.id).put("customer_name", CustomerModel.identity(customer)).put("order_ref", customer).put("source", o.source)
                .put("assigned_agent", o.assignedAgent).put("pending", PENDING.size()));
    }

    /**
     * The caller becomes a member of the pool: only agents whose name is the configured prefix plus a number may. It gets its
     * colour from its number, and the colour is returned (the handler knows its own colour).
     */
    @OPERATION
    void joinPool(OpFeedbackParam<String> colorOut) {
        String me = caller();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(workerPrefix) + "(\\d+)").matcher(me);
        if (!m.matches()) {
            failed(OrgLedger.INSTANCE.deny(me, "join_pool", "OrderQueue.joinPool", "name_is_not_" + workerPrefix + "_number"));
            return;
        }
        List<String> palette = palette();
        String color = palette.get(Math.floorMod(Integer.parseInt(m.group(1)) - 1, palette.size()));
        COLORS.put(me, color);
        WORKERS.add(me);
        colorOut.set(color);
    }

    // ------------------------------------------------------------------------------------------- skate_handler agents

    /**
     * Waits (without blocking the artifact) for the next order and claims it. A worker holds one claim at a time; the
     * claim is what org_manager checks before it gives the agent the order_builder role.
     */
    @OPERATION
    void takeOrder(OpFeedbackParam<String> ticket, OpFeedbackParam<String> customer,
                   OpFeedbackParam<String> front, OpFeedbackParam<String> rear,
                   OpFeedbackParam<Integer> torque, OpFeedbackParam<Integer> deadlineMs,
                   OpFeedbackParam<Double> wTime, OpFeedbackParam<Double> wEnergy,
                   OpFeedbackParam<Double> wQuality, OpFeedbackParam<Double> price,
                   OpFeedbackParam<String> source) {
        String me = caller();
        if (!WORKERS.contains(me)) {
            failed(OrgLedger.INSTANCE.deny(me, "take_order", "OrderQueue.takeOrder", "not_a_registered_worker"));
            return;
        }
        if (CLAIMS.containsKey(me)) { failed("order_already_claimed"); return; }
        Order o;
        while ((o = PENDING.poll()) == null) await_time(200);
        o.assignedAgent = me;
        CLAIMS.put(me, o);
        TAKEN.incrementAndGet();
        publishPending();
        if (!o.ticket.isEmpty()) {
            WebOrderApi.Ticket t = WebOrderApi.TICKETS.get(o.ticket);
            if (t != null) t.agent = me;                              // web status: queued -> admitted
        }
        FactoryState.INSTANCE.appendEvent(new JSONObject().put("event_type", "work_order_assigned")
                .put("work_order_id", o.id).put("assigned_agent", me));
        ticket.set(o.ticket); customer.set(o.customer); front.set(o.front); rear.set(o.rear);
        torque.set(o.torque); deadlineMs.set(o.deadlineMs);
        wTime.set(o.wTime); wEnergy.set(o.wEnergy); wQuality.set(o.wQuality); price.set(o.price);
        source.set(o.source);
    }

    /** The worker could not be admitted (or gives the order up): the claim ends, a web ticket is rejected. */
    @OPERATION
    void abandonOrder(String reason) {
        Order o = CLAIMS.remove(caller());
        if (o == null) { failed("no_claim"); return; }
        if (!o.ticket.isEmpty()) {
            WebOrderApi.Ticket t = WebOrderApi.TICKETS.get(o.ticket);
            if (t != null) t.rejected = reason;
        }
        FactoryState.INSTANCE.appendEvent(new JSONObject().put("event_type", "work_order_abandoned")
                .put("work_order_id", o.id).put("agent", caller()).put("customer_name", CustomerModel.identity(o.customer)).put("order_ref", o.customer).put("reason", reason));
    }

    // ----------------------------------------------------------------------------------------------------- manager

    @OPERATION
    void holdsClaim(String agent, OpFeedbackParam<Boolean> out) { out.set(CLAIMS.containsKey(agent)); }

    /** The agent assigned to an order that is still in the queue or claimed: "unassigned", a handler's name, or null if unknown. */
    @OPERATION
    void assignedAgent(int orderId, OpFeedbackParam<String> out) { out.set(assignedAgentOf(orderId)); }

    static String assignedAgentOf(int orderId) {
        for (Order o : PENDING) if (o.id == orderId) return o.assignedAgent;
        for (Order o : CLAIMS.values()) if (o.id == orderId) return o.assignedAgent;
        return null;
    }

    // ------------------------------------------------------------------------------------------------- SkateArtifact

    /**
     * Uses up the claim of this agent if the skate it is about to open is exactly the order it claimed
     * (colours, torque, deadline, price, source and ticket; the focus profile too when the customer gave one, as proportions).
     * Returns null when accepted (idOut[0] = the id the order got in the queue), otherwise the reason.
     */
    static String consumeClaim(String agent, String customer, String front, String rear, int torque, int deadlineMs,
                               double wTime, double wEnergy, double wQuality, double price, String source, String ticket,
                               int[] idOut) {
        Order c = CLAIMS.get(agent);
        if (c == null) return "no_order_claimed";
        boolean same = c.customer.equals(customer) && c.front.equals(front) && c.rear.equals(rear) && c.torque == torque
                && c.deadlineMs == deadlineMs && Math.abs(c.price - price) < 1e-6 && c.source.equals(source)
                && c.ticket.equals(ticket == null ? "" : ticket);
        // The skateboard agent turns a customer's weights into shares that sum to 1 (6,2,2 -> 0.6,0.2,0.2): the profile
        // is the same when the proportions are the same.
        double cs = c.wTime + c.wEnergy + c.wQuality, as = wTime + wEnergy + wQuality;
        if (same && cs > 0)
            same = as > 0 && Math.abs(c.wTime / cs - wTime / as) < 1e-6 && Math.abs(c.wEnergy / cs - wEnergy / as) < 1e-6
                    && Math.abs(c.wQuality / cs - wQuality / as) < 1e-6;
        if (!same) return "skate_differs_from_claimed_order";
        if (!CLAIMS.remove(agent, c)) return "no_order_claimed";
        idOut[0] = c.id;
        return null;
    }

    // --------------------------------------------------------------------------------------------------------- HTTP

    /**
     * Who is doing which order: every agent of the pool with the order it is working on.
     *   "taking"   it has claimed an order (no skate yet: the role is being given, the skate made)
     *   "building" it owns a skate that is not finished (that includes the ride to the Finished box)
     *   "idle"     it waits for an order
     * Pool agents are listed in the order of their numbers (skateboard2 before skateboard10).
     */
    static org.json.JSONArray agentsJson() {
        java.util.Map<String, Integer> building = new java.util.HashMap<>();
        for (SkateArtifact skate : FactoryState.INSTANCE.skates.values()) {
            String owner = skate.openOwner();
            if (owner != null) building.put(owner, skate.id());
        }
        java.util.List<String> names = new java.util.ArrayList<>(WORKERS);
        names.sort(java.util.Comparator.comparingInt(String::length).thenComparing(java.util.Comparator.naturalOrder()));
        org.json.JSONArray out = new org.json.JSONArray();
        for (String name : names) {
            Order claimed = CLAIMS.get(name);
            JSONObject a = new JSONObject().put("name", name).put("color", colorOf(name));
            if (claimed != null) a.put("state", "taking").put("order", claimed.id);
            else if (building.containsKey(name)) a.put("state", "building").put("order", building.get(name));
            else a.put("state", "idle").put("order", JSONObject.NULL);
            out.put(a);
        }
        return out;
    }

    /**
     * GET /queue/ : what the GUI shows on the left of the Empty box. "ids" are the queued orders, the next one to be
     * taken first (the skate of an order has the same id). "orders" are the same orders and then the claimed ones (no skate
     * yet), each with its assigned agent. Web orders the intake has not queued yet only count in "pending".
     */
    static JSONObject statusJson() {
        org.json.JSONArray ids = new org.json.JSONArray(), orders = new org.json.JSONArray();
        for (Order o : PENDING) {
            ids.put(o.id);
            orders.put(orderJson(o));
        }
        for (Order o : CLAIMS.values()) orders.put(orderJson(o));
        return new JSONObject()
                .put("ids", ids)
                .put("orders", orders)
                .put("agents", agentsJson())
                .put("pending", PENDING.size() + WebOrderApi.PENDING.size())
                .put("claimed", CLAIMS.size())
                .put("workers", WORKERS.size())
                .put("submitted", SUBMITTED.get())
                .put("taken", TAKEN.get());
    }

    private static JSONObject orderJson(Order o) {
        return new JSONObject().put("id", o.id).put("customer", o.customer).put("source", o.source)
                .put("assigned_agent", o.assignedAgent);
    }
}