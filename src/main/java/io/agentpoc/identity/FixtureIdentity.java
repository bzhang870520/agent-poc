package io.agentpoc.identity;

import io.agentpoc.domain.Contracts.Principal;
import io.agentpoc.domain.Contracts.PrincipalType;
import io.agentpoc.domain.Failure;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Explicit synthetic identities only. This is not a production identity provider. */
@Component
public class FixtureIdentity {
    private final Map<String, Principal> principals;

    public FixtureIdentity(@Value("${poc.caller-token}") String caller,
                           @Value("${poc.other-token}") String other,
                           @Value("${poc.worker-token}") String worker,
                           @Value("${poc.denied-token}") String denied) {
        if (caller.isBlank() || other.isBlank() || worker.isBlank() || denied.isBlank()
                || java.util.Set.of(caller, other, worker, denied).size() != 4) {
            throw new IllegalArgumentException("Distinct, nonempty PoC fixture tokens required");
        }
        principals = Map.of(caller, new Principal("tenant-01", "agent-01", PrincipalType.AGENT),
                            other, new Principal("tenant-01", "agent-02", PrincipalType.AGENT),
                            denied, new Principal("tenant-01", "agent-denied", PrincipalType.AGENT),
                            worker, new Principal("tenant-01", "worker-01", PrincipalType.WORKER));
    }

    public Principal authenticate(String authorization, PrincipalType expectedType) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw new Failure(401, "UNAUTHENTICATED", "Bearer authentication required");
        }
        byte[] candidate = authorization.substring(7).getBytes(StandardCharsets.UTF_8);
        Principal found = principals.entrySet().stream()
                .filter(entry -> MessageDigest.isEqual(candidate, entry.getKey().getBytes(StandardCharsets.UTF_8)))
                .map(Map.Entry::getValue).findFirst()
                .orElseThrow(() -> new Failure(401, "UNAUTHENTICATED", "Invalid credentials"));
        if (found.type() != expectedType) throw Failure.forbidden();
        return found;
    }
}
