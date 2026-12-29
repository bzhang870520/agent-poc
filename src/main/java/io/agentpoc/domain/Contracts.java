package io.agentpoc.domain;

import java.time.Instant;
import java.util.List;

public final class Contracts {
    private Contracts() {}
    public enum PrincipalType { AGENT, WORKER, HUMAN }
    public enum TaskState { ACCEPTED, RUNNING, WAITING_APPROVAL, RECONCILING, FAILED, COMPLETED, CANCELED }
    public record Principal(String tenantId, String principalId, PrincipalType type) {}
    public record CreateTask(String requestedCapabilityId, String capabilityVersion,
                             String inputArtifactRef, String submissionKey) {}
    public record TaskView(String controlTaskId, TaskState status, long revision,
                           String capabilityId, String capabilityVersion,
                           String inputArtifactRef, String resolutionEvidenceId,
                           String artifactId) {}
    public record Admission(TaskView task, boolean replayed) {}
    public record Lease(String attemptId, String controlTaskId, String workerId,
                        long leaseEpoch, Instant expiresAt, String capabilityId,
                        String capabilityVersion, String inputArtifactRef, GraphWork graphWork) {}
    public record GraphInput(String name, String artifactId, int version, String contents) {}
    public record GraphWork(String graphId, String nodeId, List<GraphInput> inputs) {}
    public record A2AReceipt(String remoteAgentId, String endpoint, String skillId, String cardDigest,
                             String messageId, String remoteTaskId, String remoteContextId, String responseKind) {}
    public record Completion(String eventId, long leaseEpoch, long producerSequence,
                             String result, A2AReceipt a2aReceipt) {}
    public record CompletionReceipt(String controlTaskId, String attemptId, long taskRevision,
                                    boolean replayed) {}
    public record ArtifactView(String artifactId, int version, String contents) {}
    public record InboxResult(String deliveryId, String controlTaskId, String artifactId, boolean acknowledged) {}
    public record ErrorView(String code, String message) {}
}
