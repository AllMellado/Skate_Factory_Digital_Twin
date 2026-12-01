
// The station types every order has to go through.
base_stations(["Trunks", "Wheels", "Torque", "Optional"]).

// Norms this skate is subject to (declared in src/org/factory-norms.npl).
// Each one is turned into a projected risk in [0,1] for every candidate
// station instance (see +!norm_risk); a candidate's score is the weighted sum.
//   n_complete_assembly -> structural: base_stations that are not visited yet are the only options
//   n_max_duration      -> projected finish time vs this order's own deadline
//   n_energy_budget     -> projected energy vs energy_budget (observed from quality_policy)
//   n_content_correct   -> chance that no pass (so far + still to come) applies a wrong torque/color
// Add another norm by giving it a norm_weight/2 and a +!norm_risk(<id>,Ctx,Risk) plan.
// Penalty declared on quality_policy's "severity" property; change the
// numbers there (or call setSeverity at runtime) to tell every skateboard
// directly which sanction is worse.
norm_weight(n_max_duration,      W) :- severity(_,W,_,_).
norm_weight(n_content_correct,   W) :- severity(_,_,W,_).
norm_weight(n_energy_budget,     W) :- severity(_,_,_,W).

norm_label(n_complete_assembly, "skipping a station").
norm_label(n_max_duration,      "missing the deadline").
norm_label(n_content_correct,   "getting the content wrong").
norm_label(n_energy_budget,     "going over the energy budget").

// ---------------------------------------------------------------------------------------------------------------
// A skate handler belongs to a small, fixed pool and serves ONE order at a time, for ever. The size of the pool is
// "handlers N" in config/factory.conf (the generated .jcm then makes skate_handler1 .. N); each
// one joins the pool by itself (joinPool: its name must be the prefix order_queue was configured with).
//   1. takeOrder        waits in order_queue for the next order and claims it
//   2. admission        org_manager gives it the order_builder role for this order (it checks the claim)
//   3. skate artifact   makeArtifact + open: the skate is created from the order and shows up in the Empty box
//   4. the line         it walks the skate through the stations; the stations change the skate artifact
//   5. finishOrder      the order is complete and org_manager takes the role back
//   6. reset            forget the order, back to 1 with the next order (and a new skate artifact)
// ---------------------------------------------------------------------------------------------------------------

+!start <-
   !await_org;    // (inc/org_member.asl) the organisation is built by org_manager while the agents start
   lookupArtifact("order_queue",QueueId);
   -+queue_id(QueueId);
   lookupArtifact("factory_org",LedgerId);
   -+ledger_id(LedgerId);
   joinPool(MyColor)[artifact_id(QueueId)];   // the pool is the agents called <prefix><number>: nobody has to register us
   -+my_color(MyColor);                       // and the pool tells us our colour: the colour of every skate we build
   .print("Joined the pool, colour ",MyColor);
   !connect_factory;
   -+orders_done(0);
   .my_name(Me);
   .print(Me," is ready and waits for orders");
   !!await_order.

-!start <-
   .print("Could not connect to the factory yet - trying again");
   .wait(1000);
   !start.

// the factory artifacts every order needs; focused once, they stay focused for all the orders of this agent
+!connect_factory <-
   lookupArtifact("station_registry",RegistryId);
   focus(RegistryId);
   -+registry_id(RegistryId);
   lookupArtifact("routing_rules",RoutingId);
   focus(RoutingId);
   -+routing_id(RoutingId);
   lookupArtifact("storage_rack",EmptyId);
   focus(EmptyId);
   -+empty_id(EmptyId);
   lookupArtifact("finished_storage",FinishedId);
   focus(FinishedId);
   -+finished_id(FinishedId);
   lookupArtifact("quality_control_station",QcStationId);      // the box every skate passes before Finished
   -+qc_station_id(QcStationId);
   // observes energy_budget(B), the threshold of norm n_energy_budget
   lookupArtifact("quality_policy",PolicyId);
   focus(PolicyId).

// ---- 1. take the next order ----------------------------------------------------------------------------------
+!await_order <-
   !await_role_released(0);            // the previous order's role must be gone before a new claim is made
   .abolish(admitted_role(_));
   ?queue_id(QueueId);
   takeOrder(Ticket,Customer,Front,Rear,Torque,Deadline,Wt,We,Wq,Price,Source)[artifact_id(QueueId)];   // waits until there is one
   -+order_spec(Customer,Front,Rear,Torque,Deadline,Price,focus(Wt,We,Wq),Source,Ticket);
   .print("Took the order of ",Customer," from the queue");
   // 2. org_manager checks that this agent really holds a claim, then gives it the role
   .send(org_manager,achieve,admit_worker);
   !await_admission(0);
   !prepare_order;
   !start_order.

// Any failure on the way (no admission, take/open refused ...) ends up here: give back what was claimed, wait, start over.
-!await_order[error_msg(M)] <-
   .print("Could not take or start an order (",M,") - trying again");
   !retry_order.
-!await_order <-
   .print("Could not take or start an order - trying again");
   !retry_order.

+!retry_order <-
   !release_claim;
   .send(org_manager,achieve,release_worker);
   .wait(1000);
   !!await_order.

// a claim that was never used up must not block the agent (or the order) for ever
+!release_claim <-
   ?queue_id(QueueId);
   abandonOrder("agent_error")[artifact_id(QueueId)].
-!release_claim <- true.

// org_manager takes order_builder back after finishOrder; until then no new order may be claimed
+!await_role_released(N) <-
   .my_name(Me);
   ?ledger_id(LedgerId);
   hasRole(Me,order_builder,Has)[artifact_id(LedgerId)];
   if (Has == true) {
      if (N > 0 & N mod 25 == 0 & not order_id(_)) { .send(org_manager,achieve,release_worker); } 
      if (N > 0 & N mod 50 == 0) { .print("Still waiting for org_manager to take order_builder back"); }
      .wait(200);
      N1 = N + 1;
      !await_role_released(N1);
   }.

+!await_admission(_) : admitted_role(order_builder) <-
   .print("Admitted as order_builder").
+!await_admission(_) : admission_denied(_)[source(org_manager)] <-
   .abolish(admission_denied(_));
   !give_order_up("admission_denied").
+!await_admission(N) : N < 300 <-
   .wait(100);
   N1 = N + 1;
   !await_admission(N1).
+!await_admission(_) <-
   !give_order_up("admission_timeout").

// The order cannot be built by this agent: a web ticket is rejected, a random order is dropped. The intention fails on
// purpose, so that await_order stops here (no skate is made without the role) and -!await_order starts over.
+!give_order_up(Reason) <-
   ?queue_id(QueueId);
   abandonOrder(Reason)[artifact_id(QueueId)];
   .print("Gave the order up: ",Reason);
   .fail.

// ---- 2./3. what to build and how ----------------------------------------------------------------------------
+!prepare_order <-
   !choose_focus;   // see inc/skate_focus.asl
   !choose_speed;
   !decide_spec;
   -+visited([]);
   -+energy_used(0);
   -+content_ok(true);
   -+done_count(0).

// The customer (or order_creator) already decided the whole specification; it came out of order_queue.
+!decide_spec : order_spec(Customer,Front,Rear,Torque,Deadline,Price,_,Source,_) <-
   -+torque_setting(Torque);
   -+wheel_color_front(Front);
   -+wheel_color_rear(Rear);
   -+client_name(Customer);
   -+chosen_deadline(Deadline);
   -+order_price(Price);
   -+order_source(Source).

// head and starter of the order process: make the skate artifact, open it with the order, release it into the line
+!start_order <-
   .my_name(Me);
   ?torque_setting(Torque);
   ?wheel_color_front(Front);
   ?wheel_color_rear(Rear);
   ?client_name(Client);
   ?order_source(Source);
   ?order_price(Price);
   ?focus_weights(Wt,We,Wq);
   ?chosen_deadline(Deadline);
   ?order_spec(_,_,_,_,_,_,_,_,Ticket);
   ?empty_id(EmptyId);
   ?orders_done(K);
   K1 = K + 1;
   -+orders_done(K1);
   .concat(Me,"_skate",K1,SkateName);          // e.g. skate_handler3_skate2: the artifact that keeps the state of this order
   cartago.invoke_obj("java.lang.System",currentTimeMillis,StartTime);
   -+order_start_time(StartTime);
   -+order_deadline_ms(Deadline);
   .print("Starting a New Order");
   // the skate artifact keeps the state of this order from now on (specification, parts, energy, verdicts ...)
   makeArtifact(SkateName,"skt.SkateArtifact",[],SkateId);
   focus(SkateId);
   -+skate_id(SkateId);
   open(Client,Front,Rear,Torque,Deadline,Source,Wt,We,Wq,Price,Ticket,OrderId,Budget)[artifact_id(SkateId)];
   releaseSkate(OrderId)[artifact_id(EmptyId)];
   +order_energy_budget(Budget);
   .random([1000,2000,3000,4000],X0);
   jia.scaled_ms(X0,X);
   .wait(X);
   -+order_id(OrderId);
   !enter_next_station.

// ---- 5./6. the order is finished (called by the finish plans in inc/shortcut.asl) -------------------------------
+!order_complete <-
   ?order_id(OrderId);
   .print("Order ",OrderId," is finished - ready for the next one");
   !drop_skate;
   !reset_order_state;
   !!await_order.

+!drop_skate <-
   ?skate_id(SkateId);
   stopFocus(SkateId).
-!drop_skate <- true.

// Everything this agent believes about ONE order. The next order starts from a clean slate.
+!reset_order_state <-
   .abolish(order_id(_));
   .abolish(order_spec(_,_,_,_,_,_,_,_,_));
   .abolish(torque_setting(_));
   .abolish(wheel_color_front(_));
   .abolish(wheel_color_rear(_));
   .abolish(client_name(_));
   .abolish(chosen_deadline(_));
   .abolish(order_price(_));
   .abolish(order_source(_));
   .abolish(order_energy_budget(_));
   .abolish(order_start_time(_));
   .abolish(order_deadline_ms(_));
   .abolish(elapsed(_));
   .abolish(urgency(_));
   .abolish(chosen_artifact(_,_));
   .abolish(speed(_));
   .abolish(focus_weights(_,_,_));
   .abolish(focus_label(_));
   .abolish(visited(_));
   .abolish(energy_used(_));
   .abolish(content_ok(_));
   .abolish(done_count(_));
   .abolish(requirements_ok(_));
   .abolish(shortcut_pending);
   .abolish(shortcut_blocked);
   .abolish(my_scheme(_,_,_));
   .abolish(skate_id(_)).

// Turns the raw scoring output into the skate explaining its own reasoning.
// e.g. "Choosing Wheels (wheels_b) next, risk of missing the deadline 5%,
// getting the content wrong 20%, going over the energy budget 0%. Considered
// 7 other option(s); the next best was torque_b at score 14.2."
+!explain_choice(pair(Type,ArtName),Score,Risks,Options) <-
   !norm_risk_text(Risks,RiskText);
   !alt_text(Options,ArtName,AltText);
   RoundedScore = math.round(Score*10)/10;
   ?focus_label(Focus);
   .print("Choosing ",Type," (",ArtName,") next - ",RiskText,". ",AltText," (score ",RoundedScore,", focus ",Focus,")").

+!norm_risk_text([],Text) <- Text = "no meaningful norm risk here".

+!norm_risk_text(Risks,Text) <- !norm_risk_parts(Risks,Parts); Text = Parts.

+!norm_risk_parts([risk(N,Pct)],Text) <-
   ?norm_label(N,Label);
   .concat("risk of ",Label," ",Pct,"%",Text).

+!norm_risk_parts([risk(N,Pct)|Rest],Text) <-
   ?norm_label(N,Label);
   !norm_risk_parts(Rest,RestText);
   .concat("risk of ",Label," ",Pct,"%, ",RestText,Text).

+!alt_text(Options,Chosen,Text) <-
   .findall(sc(I,S),(.member(opt(I,S),Options) & I \== Chosen),Rivals);
   if (Rivals == []) {
      Text = "it was the only option available";
   } else {
      !min_opt(Rivals,sc(BestI,BestS));
      .length(Rivals,N);
      RoundedBestS = math.round(BestS*10)/10;
      .concat("considered ",N," other option(s); the next best was ",BestI," at score ",RoundedBestS,Text);
   }.

+!min_opt([X],X) <- true.
+!min_opt([sc(I,S)|Rest],Best) <-
   !min_opt(Rest,sc(RI,RS));
   if (S <= RS) { Best = sc(I,S); } else { Best = sc(RI,RS); }.

+!collect_candidates([],[]) <- true.
+!collect_candidates([Type|Rest],AllCands) <-
   ?registry_id(RegId);
   getInstances(Type,Names)[artifact_id(RegId)];
   !pair_type(Type,Names,TypeCands);
   !collect_candidates(Rest,RestCands);
   !append_lists(TypeCands,RestCands,AllCands).

+!pair_type(_,[],[]) <- true.
+!pair_type(Type,[N|Ns],[pair(Type,N)|Rest]) <-
   !pair_type(Type,Ns,Rest).

+!append_lists([],L,L) <- true.
+!append_lists([H|T],L2,[H|R]) <-
   !append_lists(T,L2,R).


+!compute_urgency <-
   cartago.invoke_obj("java.lang.System",currentTimeMillis,Now);
   ?order_start_time(StartTime);
   ?order_deadline_ms(Deadline);
   Elapsed = Now - StartTime;
   Urgency = Elapsed / Deadline;
   -+elapsed(Elapsed);
   -+urgency(Urgency).

// loop that visists all station eventually
+!enter_next_station <-
   ?visited(V);
   ?base_stations(Base);
   !compute_urgency;
   !decide_next_station(Base,V,Next);
   if (Next == done) {
      !finish_order;   // inc/shortcut.asl: normal completion, or a shortcut attempt
   } else {
      Next = pair(Type,ArtName);
      ?order_id(OrderId);
      lookupArtifact(ArtName,ArtId);
      focus(ArtId);
      -+chosen_artifact(ArtId,OrderId);
      ?speed(Speed);
      !ride(Type);                              // the skate rides the conveyor to that station type first
      .print("Entering ",Type," -> instance ",ArtName);
      enter(OrderId,Speed)[artifact_id(ArtId)]; // trunks , wheels, torque, optional
   }.

// The conveyor takes time, and the skate artifact knows how much (the belt speed is a setting of the factory): the ride is
// recorded on the skate (the GUI draws exactly this ride) and the agent waits for it. Nothing happens to the order until the
// skate has arrived: it enters the station, or the order is finished, only after the ride.
// The last station is done. The skate rides to the quality control box and waits there: quality_control looks into the order and
// puts its four verdicts on the skate. Only then does the box let it go (finishOrder would refuse it otherwise).
+!inspect_order <-
   ?order_id(OrderId);
   ?qc_station_id(QcStationId);
   !ride("QualityControl");
   enter(OrderId)[artifact_id(QcStationId)];
   .print("Order ",OrderId," is in the quality control box");
   !await_inspection(OrderId,0).

+!await_inspection(OrderId,N) <-
   ?qc_station_id(QcStationId);
   isInspected(OrderId,Done)[artifact_id(QcStationId)];
   if (Done == true) {
      .print("Order ",OrderId," passed quality control");
   } else {
      if (N > 0 & N mod 100 == 0) { .print("Order ",OrderId," is still waiting for quality control"); }
      .wait(100);
      N1 = N + 1;
      !await_inspection(OrderId,N1);
   }.

+!ride(Destination) <-
   ?skate_id(SkateId);
   startTransit(Destination,Ms)[artifact_id(SkateId)];
   if (Ms > 0) { .wait(Ms); }.

// Decides the next station AND the instance of that station.
// Every instance of every station still to be visited is estimated once; the
// candidates (instances of unlocked stations) are then scored against the norms.
+!decide_next_station(Req,Visited,Next) <-
   .findall(S,(.member(S,Req) & not .member(S,Visited)),Remaining);
   if (Remaining == []) {
      Next = done;
   } else {
      !filter_unlocked(Remaining,Visited,Unlocked);
      if (Unlocked == []) {
         .print("WARNING: no unlocked station - check routing_rules for a cycle. Remaining: ",Remaining);
         .wait(500);
         !decide_next_station(Req,Visited,Next);
      } else {
         !collect_candidates(Remaining,AllInstances);
         ?speed(Speed);
         !estimate_all(AllInstances,Speed,Estimates);
         !best_per_type(Remaining,Estimates,Bests);
         !consider_shortcut(Remaining,Bests,Skip);      // inc/shortcut.asl: is skipping a station worth its sanction?
         if (Skip == true) {
            Next = done;
         } else {
            .findall(est(T,A,W,Sv,E,F),(.member(est(T,A,W,Sv,E,F),Estimates) & .member(T,Unlocked)),Candidates);
            !score_candidates(Candidates,Bests,Scored);
            !pick_min(Scored,scored(Next,BestScore,BestRisks));
            .findall(opt(Inst,Sc),.member(scored(pair(_,Inst),Sc,_),Scored),Options);
            !explain_choice(Next,BestScore,BestRisks,Options);
         }
      }
   }.

// One est(Type,Instance,WaitMs,ServiceMs,Energy,FaultProb) per instance.
+!estimate_all([],_,[]) <- true.
+!estimate_all([pair(Type,ArtName)|Rest],Speed,[est(Type,ArtName,W,Sv,E,F)|ERest]) <-
   lookupArtifact(ArtName,ArtId);
   getEstimate(Speed,W,Sv,E,F)[artifact_id(ArtId)];
   !estimate_all(Rest,Speed,ERest).

// Best case per still-to-visit type (cheapest instance for each figure);
// used as the optimistic forecast of the stations that come after the candidate.
+!best_per_type([],_,[]) <- true.
+!best_per_type([T|Ts],Ests,[best(T,Sv,E,F)|Rest]) <-
   .findall(X,.member(est(T,_,_,X,_,_),Ests),Svs);
   .min(Svs,Sv);
   .findall(X,.member(est(T,_,_,_,X,_),Ests),Es);
   .min(Es,E);
   .findall(X,.member(est(T,_,_,_,_,X),Ests),Fs);
   .min(Fs,F);
   !best_per_type(Ts,Ests,Rest).

// Forecast of everything except the candidate's own type:
// future(CandidateType,Bests,ServiceMsSum,EnergySum,ProbAllPassesCorrect)
+!future(_,[],0,0,1) <- true.
+!future(T,[best(T,_,_,_)|Rest],Sv,E,P) <- !future(T,Rest,Sv,E,P).
+!future(T,[best(T2,Sv2,E2,F2)|Rest],Sv,E,P) : T2 \== T <-
   !future(T,Rest,Sv1,E1,P1);
   Sv = Sv1 + Sv2;
   E = E1 + E2;
   P = P1 * (1 - F2).

// Lower score is better: weighted expected norm violation, plus the wait in
// seconds as a tie-breaker (so equally safe options pick the quicker one).
+!score_candidates([],_,[]) <- true.
+!score_candidates([est(Type,ArtName,W,Sv,E,F)|Rest],Bests,[scored(pair(Type,ArtName),Score,Risks)|SRest]) <-
   !future(Type,Bests,FSv,FE,FP);
   .findall(N,norm_weight(N,_),Norms);
   !norm_costs(Norms,ctx(W,Sv,E,F,FSv,FE,FP),NormCost,Risks);
   !soft_cost(ctx(W,Sv,E,F,FSv,FE,FP),SoftCost);
   Score = NormCost + SoftCost + W / 1000;
   !score_candidates(Rest,Bests,SRest).

+!norm_costs([],_,0,[]) <- true.
+!norm_costs([N|Ns],Ctx,Total,[risk(N,Pct)|Risks]) <-
   !norm_risk(N,Ctx,Risk);
   ?norm_weight(N,Wt);
   !focus_multiplier(N,Mult);    // this skateboard's focus scales how much the norm matters to it
   Pct = math.round(Risk * 100);
   !norm_costs(Ns,Ctx,RestTotal,Risks);
   Total = Wt * Mult * Risk + RestTotal.

// Risk of violating each norm if this candidate is chosen (0 = safe, 1 = violated).
// ctx(WaitMs,ServiceMs,Energy,FaultProb, FutureServiceMs,FutureEnergy,FutureProbCorrect)
+!norm_risk(n_max_duration,ctx(W,Sv,_,_,FSv,_,_),Risk) <-
   ?elapsed(Elapsed);
   ?order_deadline_ms(Deadline);
   Projected = Elapsed + W + Sv + FSv;
   !ramp(Projected,Deadline,Risk).

+!norm_risk(n_energy_budget,ctx(_,_,E,_,_,FE,_),Risk) <-
   ?energy_used(Used);
   if (eff_budget(Budget)) {
      Projected = Used + E + FE;
      !ramp(Projected,Budget,Risk);
   } else {
      Risk = 0;
   }.

+!norm_risk(n_content_correct,ctx(_,_,_,F,_,_,FP),Risk) <-
   if (content_ok(true)) {
      Risk = 1 - (1 - F) * FP;
   } else {
      Risk = 1;   // already violated: nothing left to protect
   }.

// 0 up to 90% of the limit, 1 from 110%, linear in between (keeps a safety margin).
+!ramp(Projected,Limit,Risk) <-
   V = (Projected - 0.9 * Limit) / (0.2 * Limit);
   if (V <= 0) {
      Risk = 0;
   } else {
      if (V >= 1) { Risk = 1; } else { Risk = V; }
   }.

+!pick_min([X],X) <- true.
+!pick_min([scored(C,Score,R)|Rest],Best) <-
   !pick_min(Rest,scored(RC,RScore,RR));
   if (Score <= RScore) {
      Best = scored(C,Score,R);
   } else {
      Best = scored(RC,RScore,RR);
   }.

+!filter_unlocked([],_,[]) <- true.
+!filter_unlocked([S|Rest],Visited,Result) <-
   ?routing_id(RoutingId);
   getRequiredPredecessors(S,Prereqs)[artifact_id(RoutingId)];
   .findall(P,(.member(P,Prereqs) & not .member(P,Visited)),Missing);
   !filter_unlocked(Rest,Visited,RestResult);
   if (Missing == []) {
      Result = [S|RestResult];
   } else {
      Result = RestResult;
   }.

// Processing (reactive: fires once the twin confirms work has actually started)
+station_started(Station,TableId,OrderId) : order_id(OrderId) <-
   !process_station(Station,TableId).

+!process_station(Station,TableId) <-
   .print("Processing ",Station," on ",TableId);
   . // nothing to actively do while the twin's timer runs; kept as its own
         // plan so a future strategy has a real place to react mid-processing.

// The twin signals station_done once the station finishes
+station_done(Station,OrderId,TorqueApplied,ColorApplied,RequirementMet,EnergyUsed) : order_id(OrderId) <-
   if (not RequirementMet) { -+requirements_ok(false); }
   .print(Station," done - torque=",TorqueApplied," color=",ColorApplied," energy=",EnergyUsed," reqs=",RequirementMet);
   // Bookkeeping the norm projections rely on (same rules quality_control applies at the end).
   ?energy_used(Used);
   NewUsed = Used + EnergyUsed;
   -+energy_used(NewUsed);
   ?done_count(N);
   ?torque_setting(TorqueWanted);
   ?wheel_color_front(ColorFront);
   ?wheel_color_rear(ColorRear);
   if (N == 0) { ColorWanted = ColorFront; } else { ColorWanted = ColorRear; }
   if (TorqueApplied \== TorqueWanted | ColorApplied \== ColorWanted) { -+content_ok(false); }
   N1 = N + 1;
   -+done_count(N1);
   // Decide the next station only now, so energy/content above are up to date.
   !enter_next_station.
//    ?visited(V);
//    -+visited([Station|V]);
//    !exit_station(Station).

// requirements_ok is updated in +station_done (the only event that carries RequirementMet); visited in !exit_station
+station_ready_to_exit(Station,OrderId) : order_id(OrderId) <-
   !exit_station(Station).

+!exit_station(Station) <-
   .print("Exiting Station ",Station);
   ?chosen_artifact(ArtId,OrderId);
   exit(OrderId)[artifact_id(ArtId)];
   ?visited(V);
   -+visited([Station|V]).
   // the next station is chosen in +station_done, right after the station reports its result

{ include("skate_focus.asl") }
{ include("shortcut.asl") }
{ include("org_member.asl") }
{ include("$jacamoJar/templates/common-cartago.asl") }
