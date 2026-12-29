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
    enum Outcome { FOUND, ALREADY_SATISFIED, UNREACHABLE, SEARCH_LIMIT }
    record PlanProposal(String goalId, String goalVersion, String snapshotId, long snapshotRevision,
                        Outcome outcome, List<ActionSpec> proposedSteps, int totalCost, int expandedStates) {}
    PlanProposal propose(GoalSpec goal, ContextSnapshot context, List<ActionSpec> candidates);
}
