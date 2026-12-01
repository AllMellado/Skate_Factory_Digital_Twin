// order_intake: turns web orders (queued by the HTTP API) into orders of the order queue.
// It derives the focus profile and puts the order in order_queue; a free skateboard agent of the pool takes it from there
// (the agent claims it, org_manager gives it the order_builder role for it, it makes the skate artifact).
// Needs role intake_clerk (given by org_manager).

{ include("org_member.asl") }

// Started by the goal in the .jcm. start_delay_ms ("order_start_delay" in config/factory.conf) lets quality_control finish
// starting before the first web order can be queued: it must be listening when the order is announced.
+!start <-
   !await_org;
   ?start_delay_ms(Delay);
   .wait(Delay);
   lookupArtifact("order_gateway",GwId);
   +gateway_id(GwId);
   lookupArtifact("order_queue",QueueId);
   +queue_id(QueueId);
   .print("Order intake online - waiting for web orders");
   !serve.

+!serve <-
   ?gateway_id(GwId);
   while (true) {
      takeWebOrder(Ticket,Customer,Front,Rear,Torque,Deadline,Wt,We,Wq,Price)[artifact_id(GwId)];
      !handle_web_order(Ticket,Customer,Front,Rear,Torque,Deadline,Wt,We,Wq,Price);
   }.

-!serve <-
   .print("Intake interrupted (is order_intake an intake_clerk?) - retrying in 5s");
   .wait(5000);
   !serve.

// Focus profile: the customer's explicit choice wins; otherwise the advisor derives one from price and
// deadline (and, in learned mode, from the outcomes of this customer's earlier orders).
+!profile_for(Customer,Price,Deadline,Wt,We,Wq,Wt1,We1,Wq1) : Wt + We + Wq > 0 <- Wt1 = Wt; We1 = We; Wq1 = Wq.
+!profile_for(Customer,Price,Deadline,_,_,_,Wt1,We1,Wq1) <-
   lookupArtifact("profile_advisor",AdvId);
   advise(Customer,Price,Deadline,Wt1,We1,Wq1,_)[artifact_id(AdvId)].

+!handle_web_order(Ticket,Customer,Front,Rear,Torque,Deadline,Wt0,We0,Wq0,Price) <-
   ?queue_id(QueueId);
   !profile_for(Customer,Price,Deadline,Wt0,We0,Wq0,Wt,We,Wq);
   .print("Web order ",Ticket," from ",Customer," -> order queue");
   submitOrder(Customer,Front,Rear,Torque,Deadline,Wt,We,Wq,Price,"web",Ticket)[artifact_id(QueueId)].

// JaCaMo joins the agent to the workspace the .jcm declares with the plans of this template.
{ include("$jacamoJar/templates/common-cartago.asl") }