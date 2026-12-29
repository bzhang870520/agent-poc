package io.agentpoc.registry;

import io.agentpoc.domain.Contracts.CreateTask;
import io.agentpoc.domain.Failure;
import org.springframework.stereotype.Component;
import java.util.UUID;

/** M1 fixture: one verified, model-free capability and one Tool Worker binding version. */
@Component
public class FixtureRegistry {
    public static final String CAPABILITY = "cap.validate-artifact";
    public static final String VERSION = "1.0.0";
    public static final String BINDING = "tool-binding-01@1";
    public record Resolution(String evidenceId, String capabilityId, String version, String bindingRef) {}
    public Resolution resolve(CreateTask request) {
        if (!CAPABILITY.equals(request.requestedCapabilityId()) || !VERSION.equals(request.capabilityVersion())) {
            throw new Failure(422, "NO_COMPATIBLE_CAPABILITY", "No compatible capability");
        }
        return new Resolution(UUID.randomUUID().toString(), CAPABILITY, VERSION, BINDING);
    }
    public static String expectedResult(String inputArtifactRef) {
        return "validated:" + inputArtifactRef;
    }
}
