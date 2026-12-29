# M7 — A2A 耐久派发与远端任务恢复

状态：Java PoC 实现；非生产 A2A Gateway，不涉及真实业务数据或真实写操作。
延续 [M6](implementation-m6.md)，使用同一个 Control Task、Graph 和 Artifact 体系，而非把 A2A Task 当成企业任务事实源。

## 1. 边界与决策

参照 [A2A v1.0.0 specification](https://a2a-protocol.org/v1.0.0/specification/) 的 SendMessage、GetTask、HTTP+JSON binding：发送结果可以是 Message 或 Task；GetTask 观察指定远端任务的当前状态。此切片不把 messageId 当作所有远端服务器保证的业务幂等键，也不把 transport failure 当成未执行证明。

```mermaid
sequenceDiagram
    participant W as Worker / A2A adapter
    participant C as Control Plane
    participant D as PostgreSQL
    participant P as Registered A2A peer
    W->>P: GET AgentCard
    W->>C: begin(leaseEpoch, peer binding)
    C->>D: commit UNKNOWN + stable messageId + exact body
    C-->>W: one-time sendAllowed=true
    W->>P: POST /message:send
    P-->>W: Task WORKING
    W->>C: observe SEND
    C->>D: commit KNOWN + remoteTaskId/contextId
    Note over W,P: disconnect or restart
    W->>C: recover expired lease (same task, new attempt)
    W->>P: GET /tasks/{remoteTaskId}
    P-->>W: COMPLETED + typed artifact
    W->>C: observe GET
    C->>D: commit COMPLETED receipt
    W->>C: completion event (new lease epoch)
    C->>D: accepted receipt + artifact + graph dependencies + Inbox
```

- Control Plane owns journal and permission to dispatch; does not call the peer. Worker owns network I/O and AgentCard validation. Peer endpoint is operator-registered loopback only; Card metadata does not authorize execution.
- R-01 — commit one send permit before the external call. UNKNOWN means permit committed, not that the peer received the request. Permit response loss and remote send response loss both fail closed. Repeated begin never grants a new send.
- R-02 — pin tenant, peer, endpoint, skill, capability version, Card digest, messageId, and exact request body. Known task binding is unique under tenant+peer+endpoint+taskId. A GET must match both remote task and context.
- R-03 — record raw SEND/GET observations under independent journal revision; record digest and source plus attempt identity. Exact observation replay does not advance revision. Remote terminal success must satisfy typed synthetic output.
- R-04 — only a committed COMPLETED journal matching the entire Completion envelope may close the control task. Completion creates the existing cp_a2a_interaction projection and local artifact atomically; sibling release and root Inbox still follow GraphService.
- R-05 — after expiry, same authenticated Worker can explicitly recover a KNOWN or COMPLETED interaction: expire old attempt, create successor with epoch+1, increment child Task revision, retain journal and remote Task. Repeated recovery returns the same successor. Old attempt cannot introduce a new observation or completion. Graph revision is separate; M6 rejects application of a patch while any active child is unresolved.
- R-06 — no automatic replay of UNKNOWN or BLOCKED. A remote failure/cancellation/rejection is retained but not treated as success; no downstream release. Recovery from a lost initial response needs peer-specific authoritative correlation (not implemented, not assumed by A2A). A pre-M7 already-running attempt lacks proof of whether SEND happened; new permits are denied.

## 2. Data and API

| Data | Authority and lifetime |
|---|---|
| cp_task / cp_attempt | Control Task and Worker lease; completion task revision follows current revision, not fixed 3 |
| cp_a2a_dispatch | Exactly one row per control child; stable messageId; immutable binding and payload; UNKNOWN→KNOWN→COMPLETED or BLOCKED |
| cp_a2a_observation | Append-only digest per journal revision, source PERMIT/SEND/GET and attempt; no claim of signed remote attestation |
| cp_a2a_interaction | Prior M2 completion-only projection; still written in local completion transaction |

[OpenAPI 0.7.0](../api/m7.openapi.yaml): Worker-only GET /v1/executions/{attemptId}/a2a?leaseEpoch=…, POST :begin, :observe, :recover (suffixes on /a2a). The same worker token used for lease acquisition is required; worker/tenant/attempt must match. 409 means stale lease/revision, binding conflict, or unsafe recovery; do not send again. Begin returns payloadJson only on the first successful permit; no later read returns it. For terminal journal replay, the Worker can reconstruct the Completion without a peer round trip.

Migration: additive PoC startup DDL marks preexisting attempts journal-disabled, defaults newly created attempts enabled; completed M6 receipt replay remains supported. Old Worker clients cannot complete a new remote execution without journal, so rollout requires updated Worker and Control Plane together. Not a production migration, not automatic distributed rollback.

## 3. Acceptance

Run on an isolated PostgreSQL and real loopback HTTP fixtures:
```sh
mvn -Pembabel test
```
**Verified 2026-12-29 14:55 CST:** Maven 3.9.12 / Java 25.0.5.1 / Spring Boot 4.2.0 / PostgreSQL 14.25: 46 tests, 0 failures, 0 errors, 0 skipped; BUILD SUCCESS. OpenAPI YAML parsed: 27 paths, 40 schemas, all local schema references resolved. This is syntax/reference verification, not a full conformance check.

No real LLM or API-key calls in ordinary test; the separate opt-in live M5 IT is not executed.

| Scenario | Evidence |
|---|---|
| AC-01 lost initial SEND response | Simulated peer 503 after receiving POST; stable messageId, UNKNOWN, exactly one send across attempts to advance, different endpoint denied, forged completion 409 |
| AC-02 known Task GET fails | Journal stores remote identity before GET; response failure, new lease after expiry, repeated recovery same successor; subsequent GETs complete same task, one POST, fencing old lease |
| AC-03 terminal receipt available | New Worker client reads stored result without network; repeated local completion event replays; one interaction |
| AC-04 concurrent contenders | Four concurrent advances; one send permit; terminal remote FAILED yields BLOCKED without artifact or Inbox |
| AC-05 restart | Actual Spring service and Worker client restarted against same PostgreSQL while real loopback peer remains alive; rebind expired lease, GET the same task; one send / two GETs / one root Inbox; applying a patch during unresolved work returns 409 |
| AC-06 authorization/migration | Caller token cannot obtain Worker permit; pre-M7 attempt cannot issue a new permit |
| AC-07 existing graph integrity | M2 wrong-context observation denied; retry via GET same peer; M1–M6 regression incl governance, GOAP, Embabel, and graph revision |

## 4. Deliberate limits / next decision

This is **one logical dispatch permit** in a cooperative fixture, not distributed exactly-once. It intentionally trades automatic liveness for avoiding an unprovable retry. A Worker receiving the permit and crashing before the POST creates the same UNKNOWN state as accepted/lost reply. No universal remote messageId lookup, operator reconciliation API, retry scheduler, authenticated callback, cross-worker takeover, remote cancellation, SLA, or full standard conformance. Observation trust is the authenticated fixture Worker, not independent remote attestation. The journal stores request body and observation digests, not all raw responses; production requires protection/retention and authenticated peer bindings. A future remote-specific dedup/lookup contract should be separately tested before enabling safe resend. Production binding should be centrally registered rather than a locally supplied fixture mapping.

Recommended M8: inbound A2A facade + subscription/GetTask projection against the Control Task event log, with durable Agent Message Gateway Inbox and replay-to-live gaplessness. Keep remote completion and delivery separate.
