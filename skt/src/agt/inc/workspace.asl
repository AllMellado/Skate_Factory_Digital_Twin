// workspace.asl -- the workspace of the factory.
// The .jcm declares it ("workspace main { agents: * ... }") together with every artifact, and JaCaMo joins each agent to it
// when it creates the agent (plans of common-cartago.asl, which every agent includes). Nothing has to be joined by hand.
// An agent that must act at once, before it can know that the join is done, waits here until the artifacts can be seen.
+!await_factory <-
   lookupArtifact("storage_rack",_).
-!await_factory <-
   .wait(100);
   !await_factory.