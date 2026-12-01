
batch_size(10).
// energy_budget(B) is observed from the quality_policy artifact (single source, shared with the skateboards).
base_stations(["Trunks", "Wheels", "Torque", "Optional"]).

norm_for_aim(all_stations_visited,n_complete_assembly).
norm_for_aim(finished_within_time,n_max_duration).
norm_for_aim(content_correct,n_content_correct).
norm_for_aim(energy_within_budget,n_energy_budget).

// Started by the goal in the .jcm (agent quality_control: ... { goals: start }). The norm board is built by org_manager
// at the same time, so it waits for the organisation first.
+!start <-
   !await_org;
   !loadNorms;
   !lookupFactory;
   .print("Quality control online.").

// The norm board is created and loaded by org_manager. Asserting facts on it
// (all_stations_visited, finished, ...) needs the quality_inspector role.
{ include("org_member.asl") }

+!loadNorms <-
   lookupArtifact("factory_norms",NormId);
   focus(NormId).

// QC does not follow the orders through the line: it only looks at the skate that is in the quality control box (below).
+!lookupFactory <-
   lookupArtifact("quality_policy",PolicyId);
   focus(PolicyId);
   +qc_policy_id(PolicyId);
   lookupArtifact("finished_storage",FinishedId);
   focus(FinishedId);
   // the quality control box: its signal says a skate is waiting to be inspected, and I tell it when I am done
   lookupArtifact("quality_control_station",GateId);
   focus(GateId);
   +qc_gate_id(GateId).

// The stations the order passed, in order: [Station, ColorApplied, TorqueApplied] per pass -> [Station, ...]
qc_stations([],[]).
qc_stations([[S,_,_]|R],[S|L]) :- qc_stations(R,L).

// The content norm: the first pass must fit the front colour, every later pass the rear colour, and every pass the torque
// (the same rule the skate itself and CustomerModel use).
qc_content_ok([],_,_,_,_).
qc_content_ok([[_,C,T]|R],Front,Rear,Torque,First) :-
   ((First == true & C == Front) | (First == false & C == Rear)) & T == Torque &
   qc_content_ok(R,Front,Rear,Torque,false).

// A skate has arrived in the quality control box (signal of the artifact quality_control_station): this is the only place I look
// into an order. I read the skate's own record from the box, decide the four norms NOW while the skate waits there, write my
// verdicts on the skate and tell the box I am done: the skate may only go on to Finished when all four verdicts are on it.
// (The elapsed time of n_max_duration is the time from the order's creation until the skate reached the box.)
+inspection_requested(OrderId) <- !qc_inspect(OrderId).

+!qc_inspect(OrderId) <-
   ?qc_gate_id(GateId);
   getSkateRecord(OrderId,SkateName,Owner,ClientName,Front,Rear,Torque,MaxMs,Ops,TE,OrderBudget,Elapsed)[artifact_id(GateId)];
   .print("Order ",OrderId," by ",ClientName," is in quality control - inspecting");
   +qc_skate(OrderId,SkateName);
   +qc_owner(OrderId,Owner);
   +qc_spec(OrderId,ClientName,Front,Rear,Torque);
   +qc_deadline(OrderId,MaxMs);
   +qc_elapsed(OrderId,Elapsed);
   ?qc_stations(Ops,V);
   +qc_visited(OrderId,V);
   .length(Ops,NOps);
   if (NOps > 0) { .nth(NOps-1,Ops,[_,LastColor,LastTorque]); +qc_applied(OrderId,LastColor,LastTorque); }
   else { +qc_applied(OrderId,"none",0); }
   .print("Order ",OrderId," - Path: ",V);

   ?base_stations(Base);
   if ( not (.member(S,Base) & not .member(S,V)) ) { AllVisited = true; } else { AllVisited = false; }
   if (Elapsed <= MaxMs) { WithinTime = true; } else { WithinTime = false; }
   // the order's own energy budget (derived from the customer's price); the policy-wide one only for an order without one
   if (OrderBudget > 0) { Budget = OrderBudget; } else { ?energy_budget(Budget); }
   if (TE <= Budget) { EnergyOk = true; } else { EnergyOk = false; }
   if (qc_content_ok(Ops,Front,Rear,Torque,true)) { ContentOk = true; } else { ContentOk = false; }

   +qc_result(OrderId,AllVisited,WithinTime,ContentOk,EnergyOk);

   // my verdict on each norm, written on the order's skate artifact (the GUI shows it next to the skate's attributes)
   !qc_publish_verdicts(OrderId,AllVisited,WithinTime,ContentOk,EnergyOk);
   completeInspection(OrderId)[artifact_id(GateId)].

-!qc_inspect(OrderId) <-
   .print("Problem: could not inspect order ",OrderId," in quality control - not inspected").

// The order is finished (it passed through the quality control box, so my result is known): facts for the norm engine, the
// sanctions that may follow, and the end of my inspection goal.
+order_finished(OrderId) : qc_spec(OrderId,ClientName,_,_,_) & qc_result(OrderId,AllVisited,WithinTime,ContentOk,EnergyOk) <-
   -qc_result(OrderId,_,_,_,_);

   // regulation board: QC's verdict on n_complete_assembly (the sanction itself comes later, see apply_sanction)
   if (regulation_on & qc_owner(OrderId,Owner)) {
      ?regulation_id(RegId);
      recordInspection(OrderId,Owner,n_complete_assembly,AllVisited)[artifact_id(RegId)];
   }

   if (AllVisited == false) { +qc_pending(OrderId,n_complete_assembly); }
   if (WithinTime == false) { +qc_pending(OrderId,n_max_duration); }
   if (ContentOk == false)  { +qc_pending(OrderId,n_content_correct); }
   if (EnergyOk == false)   { +qc_pending(OrderId,n_energy_budget); }

   .print("Order ",OrderId," by ",ClientName," Finished");
   addFact(finished(OrderId));

   if (AllVisited) { addFact(all_stations_visited(OrderId)) }
   if (WithinTime) { addFact(finished_within_time(OrderId)) }
   if (ContentOk) { addFact(content_correct(OrderId)) }
   if (EnergyOk) { addFact(energy_within_budget(OrderId)) }

   removeFact(finished(OrderId));
   removeFact(all_stations_visited(OrderId));
   removeFact(finished_within_time(OrderId));
   removeFact(content_correct(OrderId));
   removeFact(energy_within_budget(OrderId));

   if (qc_pending(OrderId,_)) {
      !!qc_cleanup_timeout(OrderId); // safety net: reset anyway if a sanction never comes
   } else {
      .print("*** Order ",OrderId," by ",ClientName," fulfilled all norms ***");
      !qc_cleanup(OrderId);   // no violation: nothing will ever ask for these beliefs
   }
   !achieve_goal(OrderId,inspect);
   .abolish(my_scheme(OrderId,_,_)).

// The verdicts stay invisible on the skate until this runs: "ok" or "violation" for each of the four norms.
+!qc_publish_verdicts(OrderId,AllVisited,WithinTime,ContentOk,EnergyOk) : qc_skate(OrderId,SkateName) <-
   lookupArtifact(SkateName,SkateId);
   !qc_verdict(SkateId,n_complete_assembly,AllVisited);
   !qc_verdict(SkateId,n_max_duration,WithinTime);
   !qc_verdict(SkateId,n_content_correct,ContentOk);
   !qc_verdict(SkateId,n_energy_budget,EnergyOk);
   -qc_skate(OrderId,SkateName).
+!qc_publish_verdicts(OrderId,_,_,_,_) <- .print("No skate artifact known for order ",OrderId," - no verdicts written").
-!qc_publish_verdicts(OrderId,_,_,_,_) <- .print("Could not write the verdicts on the skate of order ",OrderId).

+!qc_verdict(SkateId,Norm,true)  <- setVerdict(Norm,"ok")[artifact_id(SkateId)].
+!qc_verdict(SkateId,Norm,false) <- setVerdict(Norm,"violation")[artifact_id(SkateId)].

// Forget everything QC keeps about one order.
+!qc_cleanup(OrderId) <-
   .abolish(qc_skate(OrderId,_));
   .abolish(qc_spec(OrderId,_,_,_,_));
   .abolish(qc_visited(OrderId,_));
   .abolish(qc_deadline(OrderId,_));
   .abolish(qc_elapsed(OrderId,_));
   .abolish(qc_applied(OrderId,_,_));
   .abolish(qc_owner(OrderId,_)).

// A sanction of this order is over (applied, or it could not be): once none is left the order's beliefs can go.
+!qc_sanction_done(NormId,OrderId) <-
   -qc_pending(OrderId,NormId);
   if (not qc_pending(OrderId,_)) { !qc_cleanup(OrderId); }.

+!qc_cleanup_timeout(OrderId) <-
   .wait(60000);
   if (qc_pending(OrderId,_)) {
      .print("No sanction came for order ",OrderId," - resetting its beliefs anyway");
      .abolish(qc_pending(OrderId,_));
      !qc_cleanup(OrderId);
   }.

// apply_sanction, then release the order's beliefs; also when the sanction itself fails
+!sanction(NormId,OrderId) <-
   !apply_sanction(NormId,OrderId);
   !qc_sanction_done(NormId,OrderId).
   
-!sanction(NormId,OrderId) <-
   .print("Sanction ",NormId," for order ",OrderId," could not be applied");
   !qc_sanction_done(NormId,OrderId).

+order_finished(OrderId) <-
   if (qc_spec(OrderId, ClientName, ColorFront, ColorRear, Torque)){
      .print("Problem with finished Order ",OrderId, " - unkown problem");
   }else{
      .print("Problem with finished Order ",OrderId," - qc_spec missing");
   }.

//----------------- OBLIGATION PLANS -----------------------------

+obligation(Ag,Norm,Aim,Deadline) : .my_name(Ag) <-
  .print("My Obligation activated: ", Aim);
  .

+obligation(Ag,Norm,Aim,Deadline) : .my_name(Me) & Ag \== Me <-
  .print("Sending Obligation: ", obligation(Ag,Norm,Aim,Deadline));
  .send(Ag, achieve, Aim, Deadline);
  .

+sanction(n_complete_assembly, fulfilled, OrderId, Sanction) <-
   ?qc_spec(OrderId, Agent, ColorFront, ColorRear, Torque);
   ?qc_visited(OrderId, Path);
   ?base_stations(CompletePath);
   ?qc_policy_id(PolicyId);
   .print("*** Stations Visits Norm Fulfilled in Order ", OrderId, " - ",Path," of ",CompletePath," - Executing (",Sanction,") ***").

+sanction(n_complete_assembly, unfulfilled, OrderId, Sanction) <-
   ?qc_spec(OrderId, Agent, ColorFront, ColorRear, Torque);
   ?qc_visited(OrderId, Path);
   ?base_stations(CompletePath);
   ?qc_policy_id(PolicyId);
   .print("*** Stations Visits Norm Violated in Order ", OrderId, " - ",Path," of ",CompletePath," - Executing (",Sanction,") ***").

+sanction(n_content_correct, fulfilled, OrderId, Sanction) <-
   ?qc_spec(OrderId, Agent, ColorFront, ColorRear, Torque);
   ?qc_applied(OrderId, ColorApplied, TorqueApplied);
   ?qc_policy_id(PolicyId);
   .print("*** Skate Content Norm Fulfilled in Order ", OrderId, " Wanted [",ColorFront, ColorRear, Torque,"] Applied [",ColorApplied, TorqueApplied,"] - Executing (",Sanction,")  ***").

+sanction(n_content_correct, unfulfilled, OrderId, Sanction) <-
   ?qc_spec(OrderId, Agent, ColorFront, ColorRear, Torque);
   ?qc_applied(OrderId, ColorApplied, TorqueApplied);
   ?qc_policy_id(PolicyId);
   .print("*** Skate Content Norm Violated in Order ", OrderId, " Wanted [",ColorFront, ColorRear, Torque,"] Applied [",ColorApplied, TorqueApplied,"] - Executing (",Sanction,")  ***").

+sanction(n_max_duration, fulfilled, OrderId, Sanction) <-
   ?qc_spec(OrderId, Agent, ColorFront, ColorRear, Torque);
   ?qc_deadline(OrderId,Deadline);
   ?qc_elapsed(OrderId,Elapsed);
   ?qc_policy_id(PolicyId);
   .print("*** Deadline Violation Norm Fulfilled in Order ", OrderId, " [",Elapsed," / ",Deadline,"] - Executing (",Sanction,") ***").

+sanction(n_max_duration, unfulfilled, OrderId, Sanction) <-
   ?qc_spec(OrderId, Agent, ColorFront, ColorRear, Torque);
   ?qc_deadline(OrderId,Deadline);
   ?qc_elapsed(OrderId,Elapsed);
   ?qc_policy_id(PolicyId);
   .print("*** Deadline Violation Norm Violated in Order ", OrderId, " [",Elapsed," / ",Deadline,"] - Executing (",Sanction,") ***").

+sanction(n_energy_budget, fulfilled, OrderId, Sanction) <-
   ?qc_spec(OrderId, Agent, ColorFront, ColorRear, Torque);
   ?qc_policy_id(PolicyId);
   .print("*** Energy Budget Norm Fulfilled in Order ", OrderId," - Executing (",Sanction,") ***").

+sanction(n_energy_budget, unfulfilled, OrderId, Sanction) <-
   ?qc_spec(OrderId, Agent, ColorFront, ColorRear, Torque);
   ?qc_policy_id(PolicyId);
   .print("*** Energy Budget Norm Violated in Order ", OrderId," - Executing (",Sanction,") ***").


{ include("$jacamoJar/templates/common-cartago.asl") }
{ include("$jacamo/templates/common-moise.asl") }
{ include("$moise/asl/org-obedient.asl") }