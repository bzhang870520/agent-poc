package io.agentpoc.intelligence;

import java.util.List;
import java.util.Map;

/** Algorithm-neutral intelligence-plane boundary. A proposal is NOT execution or authority. */
public interface PlannerPort {
    record GoalSpec(String goalId, String version, List<String> desiredPredicates) {}
    enum Truth { TRUE, FALSE, UNKNOWN }
    record ContextSnapshot(String snapshotId, long revision, Map<String, Truth> facts) {}
    record ActionSpec(String actionId, String version, String capabilityId,
                      String capabilityVersion, List<String> preconditions,
                      List<String> expectedEffects, int cost) {}
    enum Outcome { FOUND, ALREADY_SATISFIED, UNREACHABLE, SEARCH_LIMIT, NO_PLAN }
    record PlanProposal(String goalId, String goalVersion, String snapshotId, long snapshotRevision,
                        Outcome outcome, List<ActionSpec> proposedSteps, int totalCost, Integer expandedStates) {}
    default String kind(){return "BOUNDED_GOAP";}
    record PlannerMetrics(long durationMicros,int modelCalls,Integer inputTokens,Integer outputTokens,String model,String requestedReasoningEffort,String reportedReasoningEffort){}
    record PlannerRun(PlanProposal proposal,PlannerMetrics metrics){}
    default PlannerRun run(GoalSpec goal,ContextSnapshot context,List<ActionSpec> candidates){
        long started=System.nanoTime();
        PlanProposal result=propose(goal,context,candidates);
        return new PlannerRun(result,new PlannerMetrics((System.nanoTime()-started)/1000,0,0,0,null,null,null));
    }
    PlanProposal propose(GoalSpec goal, ContextSnapshot context, List<ActionSpec> candidates);
}
