package io.agentpoc.identity;

import io.agentpoc.domain.Contracts.Principal;
import io.agentpoc.domain.Contracts.PrincipalType;
import io.agentpoc.domain.Failure;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.HashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Explicit synthetic identities only. This is not a production identity provider. */
@Component
public class FixtureIdentity {
    private final Map<String, Principal> principals;

    public FixtureIdentity(@Value("${poc.caller-token}") String caller,
                           @Value("${poc.other-token}") String other,
                           @Value("${poc.worker-token}") String worker,
                           @Value("${poc.denied-token}") String denied,
                           @Value("${poc.employee-token:}") String employee,
                           @Value("${poc.approver-token:}") String approver,
                           @Value("${poc.worker-b-token:}") String workerB,
                           @Value("${poc.worker-harness-token:}") String harness,
                           @Value("${poc.worker-remote-token:}") String remote,
                           @Value("${poc.worker-dsh-token:}") String dsh,
                           @Value("${poc.project-product-token:}") String product,
                           @Value("${poc.project-architect-token:}") String architect,
                           @Value("${poc.project-developer-token:}") String developer,
                           @Value("${poc.project-qa-token:}") String qa) {
        if (caller.isBlank() || other.isBlank() || worker.isBlank() || denied.isBlank()
                || java.util.Set.of(caller, other, worker, denied).size() != 4) {
            throw new IllegalArgumentException("Distinct, nonempty PoC fixture tokens required");
        }
        var configured = new HashMap<>(Map.of(caller, new Principal("tenant-01", "agent-01", PrincipalType.AGENT),
                            other, new Principal("tenant-01", "agent-02", PrincipalType.AGENT),
                            denied, new Principal("tenant-01", "agent-denied", PrincipalType.AGENT),
                            worker, new Principal("tenant-01", "worker-01", PrincipalType.WORKER)));
        optional(configured,employee,new Principal("tenant-01","employee-01",PrincipalType.HUMAN));
        optional(configured,approver,new Principal("tenant-01","approver-01",PrincipalType.HUMAN));
        optional(configured,workerB,new Principal("tenant-01","worker-02",PrincipalType.WORKER));
        optional(configured,harness,new Principal("tenant-01","worker-03",PrincipalType.WORKER));
        optional(configured,remote,new Principal("tenant-01","worker-04",PrincipalType.WORKER));
        optional(configured,dsh,new Principal("tenant-01","worker-05",PrincipalType.WORKER));
        optional(configured,product,new Principal("tenant-01","agent-project-product",PrincipalType.AGENT));
        optional(configured,architect,new Principal("tenant-01","agent-project-architect",PrincipalType.AGENT));
        optional(configured,developer,new Principal("tenant-01","agent-project-developer",PrincipalType.AGENT));
        optional(configured,qa,new Principal("tenant-01","agent-project-qa",PrincipalType.AGENT));
        principals=Map.copyOf(configured);
    }

    private static void optional(Map<String,Principal> map,String token,Principal principal){
        if(token.isBlank())return;
        if(map.putIfAbsent(token,principal)!=null)throw new IllegalArgumentException("Distinct fixture tokens required");
    }

    /** Public identity metadata only, not a token lookup. */
    public boolean configuredAgent(String tenant,String principal){
        return principals.containsValue(new Principal(tenant,principal,PrincipalType.AGENT));
    }

    public Principal authenticate(String authorization, PrincipalType expectedType) {
        Principal found=authenticate(authorization);
        if(found.type()!=expectedType)throw Failure.forbidden();
        return found;
    }
    public Principal authenticate(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw new Failure(401, "UNAUTHENTICATED", "Bearer authentication required");
        }
        byte[] candidate = authorization.substring(7).getBytes(StandardCharsets.UTF_8);
        Principal found = principals.entrySet().stream()
                .filter(entry -> MessageDigest.isEqual(candidate, entry.getKey().getBytes(StandardCharsets.UTF_8)))
                .map(Map.Entry::getValue).findFirst()
                .orElseThrow(() -> new Failure(401, "UNAUTHENTICATED", "Invalid credentials"));
        return found;
    }
}
