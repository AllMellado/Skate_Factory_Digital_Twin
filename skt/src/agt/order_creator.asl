{ include("org_member.asl") }

// order_creator: the random customers. Every few seconds one of them puts an order in the order queue. That is all it does.
// The skate_handlers that build the orders are none of its business: the .jcm declares how many there are, they join the pool
// by themselves and take orders from order_queue when they are free.
//
// All it needs comes from config/factory.conf (the launcher writes it into the generated .jcm as beliefs):
//   total_orders(N)            how many orders in all ("orders")
//   possible_intervals_ms(L)   the time between two orders is drawn from this list ("order_intervals", factory ms)
//   start_delay_ms(Ms)         pause after the organisation is ready, before the first order ("order_start_delay", real ms):
//                              quality_control must be listening
//   colors(L), torque_options(L), deadline_options(L)    what a random customer may ask for ("order_colors", "order_torques",
//                              "order_deadlines"; the deadlines are factory ms)

+!start <-
   !await_org; // (inc/org_member.asl) the role intake_clerk is handed out before the organisation is ready
   ?start_delay_ms(Delay);
   .wait(Delay);
   lookupArtifact("order_queue",QueueId);
   +queue_id(QueueId);
   ?total_orders(Total);
   .print("Putting ", Total, " random orders in the queue on a random timer.");
   !order_loop(1,Total).

// A random customer places an order now and then; it waits in the queue for a free skate_handler.
+!order_loop(N,Total) : N > Total <-
   .print("Done! queued ", Total, " random orders.").

+!order_loop(N,Total) <-
   ?colors(Colors);
   ?torque_options(TorqueOptions);
   ?deadline_options(DeadlineOptions);
   .concat("customer",N,Customer);
   .random(Colors,Front);
   .random(Colors,Rear);
   .random(TorqueOptions,Torque);
   .random(DeadlineOptions,Deadline0);
   jia.scaled_ms(Deadline0,Deadline);
   ?queue_id(QueueId);
   // no focus profile (0,0,0): the skate_handler that takes the order draws its own; price 100 -> the standard energy budget
   submitOrder(Customer,Front,Rear,Torque,Deadline,0,0,0,100,"creator","")[artifact_id(QueueId)];
   .print("Order ", N, "/", Total, " of ", Customer, " is in the queue");
   N1 = N + 1;
   !wait_random_interval;
   !order_loop(N1,Total).
   
+!wait_random_interval <-
   ?possible_intervals_ms(Intervals);
   .random(Intervals,Interval);
   jia.scaled_ms(Interval,WaitMs);
   .wait(WaitMs).

// JaCaMo joins the agent to the workspace the .jcm declares with the plans of this template.
{ include("$jacamoJar/templates/common-cartago.asl") }