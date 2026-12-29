package io.agentpoc.policy;

import io.agentpoc.domain.Contracts.Principal;
import io.agentpoc.domain.Contracts.PrincipalType;
import io.agentpoc.domain.Failure;
import io.agentpoc.registry.FixtureRegistry;
import io.agentpoc.graph.GraphService;
import io.agentpoc.governance.GovernanceService;
import org.springframework.stereotype.Component;

/** Read-only synthetic policy. A real PDP/PEP and delegation are later milestones. */
@Component
public class FixturePolicy {
    public void checkAdmission(Principal actor) {
        if (actor.type() != PrincipalType.AGENT || actor.principalId().equals("agent-denied")) {
            throw Failure.forbidden();
        }
    }
    public void checkExecution(Principal worker, String bindingRef) {
        if (worker.type() != PrincipalType.WORKER || (!FixtureRegistry.BINDING.equals(bindingRef) && !GraphService.BINDING.equals(bindingRef) && !GovernanceService.BINDING.equals(bindingRef))) {
            throw Failure.forbidden();
        }
    }
}
