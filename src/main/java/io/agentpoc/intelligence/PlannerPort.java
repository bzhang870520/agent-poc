package io.agentpoc.intelligence;

import java.util.List;
import java.util.Map;

/** Future intelligence-plane boundary. No execution or authority is granted by a proposal. */
public interface PlannerPort {
    record GoalSpec(String goalId, String version, List<String> desiredPredicates) {}
    enum Truth { TRUE, FALSE, UNKNOWN }
    record ContextSnapshot(String snapshotId, long revision, Map<String, Truth> facts) {}
    record ActionSpec(String actionId, String version, String capabilityId,
                      String capabilityVersion, List<String> preconditions,
                      List<String> expectedEffects, int cost) {}
    record PlanProposal(String goalId, String snapshotId, long snapshotRevision,
                        List<ActionSpec> proposedSteps) {}
    PlanProposal propose(GoalSpec goal, ContextSnapshot context, List<ActionSpec> candidates);
}
