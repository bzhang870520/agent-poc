package io.agentpoc.worker;

import io.agentpoc.domain.Contracts.Admission;
import io.agentpoc.domain.Contracts.CreateTask;
import java.time.Instant;

/** One-hop fixture resource delegation, independent of business-effect authorization and Worker lease. */
public final class WorkspaceDelegationContract {
    private WorkspaceDelegationContract(){}
    public record Issue(String grantKey,String delegatePrincipalId,long snapshotRevision,String readPath,String writePath,int ttlSeconds) {}
    public record Delegation(String delegationId,String workspaceId,String tenantId,String ownerPrincipalId,String delegatePrincipalId,
        String grantKey,long snapshotRevision,String readPath,String writePath,int ttlSeconds,Instant expiresAt,Instant revokedAt,String state) {}
    public record DelegatedTaskRequest(String delegationId,CreateTask task) {}
    public record DelegatedTask(Admission admission,String delegationId,String workspaceId,long snapshotRevision) {}
}
