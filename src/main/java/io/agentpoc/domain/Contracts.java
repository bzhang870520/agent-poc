package io.agentpoc.domain;

import java.time.Instant;

public final class Contracts {
    private Contracts() {}
    public enum PrincipalType { AGENT, WORKER }
    public enum TaskState { ACCEPTED, RUNNING, COMPLETED }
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
                        String capabilityVersion, String inputArtifactRef) {}
    public record Completion(String eventId, long leaseEpoch, long producerSequence,
                             String result) {}
    public record CompletionReceipt(String controlTaskId, String attemptId, long taskRevision,
                                    boolean replayed) {}
    public record ArtifactView(String artifactId, int version, String contents) {}
    public record InboxResult(String deliveryId, String controlTaskId, String artifactId, boolean acknowledged) {}
    public record ErrorView(String code, String message) {}
}
