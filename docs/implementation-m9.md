# M9 — Worker Gateway and replaceable Runtime Adapter

Status: verified Java PoC, scoped to the model-free M1 read-only artifact-validation capability. Extends [M8](implementation-m8.md) and [ADR-05 WorkerBinding & Event](worker-binding-event-v0.1.md). No paid LLM, production data, or real business effects.

## Architecture and boundary

```mermaid
flowchart LR
  A[Employee / external A2A Agent] --> MG[Agent Message Gateway]
  MG --> T[Control Task / durable dispatch]
  T --> WG[Worker Gateway / deterministic profile]
  subgraph control[Control Plane]
    WG --> R[Registration / connection generation]
    WG --> B[WorkerBinding / Attempt / Lease]
    B --> S[Logical Session]
    S --> W[Scoped read-only Workspace]
  end
  subgraph execution[Execution Plane]
    X[InProcessToolRuntime]
    Y[JavaSubprocessRuntime]
  end
  WG <-->|pull / heartbeat / event| X
  WG <-->|pull / heartbeat / event| Y
  WG --> E[Validated completion]
  E --> T
  E --> I[Artifact / Inbox / A2A projection]
```

Worker identity is an authenticated resource principal, not Agent business identity. WorkerType here is TOOL_EXECUTOR in both cases; RuntimeKind differs (IN_PROCESS_TOOL vs JAVA_SUBPROCESS). Both use one immutable profile read-only-validation@1, capability version 1.0.0, and immutable input. This is a concrete adapter port with two implementations, not an integration of DSH, ADK or AgentScope SDK.

## Decisions and invariants

- **R-01 — registration trust.** Only fixture Worker identities can register. Server allowlist maps worker-01 to IN_PROCESS_TOOL and worker-02 to JAVA_SUBPROCESS, version 1.0.0. A declaration cannot add capabilities or authority. One current connection generation per tenant/worker slot, database-clock TTL 60 seconds. Same instanceKey returns its original live registration; never renew on retry. An expired/superseded instance cannot revive; a fresh instance key opens generation+1. Resource type, runtime kind/version and profile are separate fields.
- **R-02 — pull scheduling.** One live managed lease per registration. Worker Gateway uses existing TaskService dispatch with row locks/SKIP LOCKED in the same transaction as Session/Workspace and attempt binding; an exact claimKey replay returns the original logical lease without extending it. If capacity exhausted, 409; queued Task remains ACCEPTED. If no work, 204 (claim not consumed). Current default M1 claim requires Worker Gateway, and managed attempts cannot bypass it through legacy completion.
- **R-03 — separate liveness.** Worker registration heartbeat and execution heartbeat are independent sequences (each starts at 0; accept next positive sequence). Duplicate current sequence returns existing deadline; a gap or stale sequence conflicts. Both use PostgreSQL clock and 60-second TTL. Renew cannot revive an expired registration or lease, nor extend permissions. Only a matching current live registration and lease may apply a new completion. Historical exact completion replay is read-only and reaches the original receipt even after expiry.
- **R-04 — explicit read-only recovery.** Reclaim requires a managed M1 predecessor which is still the RUNNING Task's active attempt and whose registration OR lease is expired. It creates a successor attempt with epoch+1, expires predecessor and increments task revision; preserves Control Task, session, workspace, capability/version and immutable seed. A stable claimKey plus unique predecessor reference yields idempotent recovery, and the one-running-attempt index fences concurrent contenders. Release marks owned active lease expired without deleting Session/Workspace. It proves neither process termination nor external effect cancellation. Generic reclaim is unavailable to non-managed, graph/A2A and governed-write work (M3 and M7 specialized pathways remain).
- **R-05 — context and filesystem boundary.** Workspace is a scoped logical read-only resource referenced by Sessions. Reuse only when tenant + caller principal + exact seed artifact ref matches. Multiple Sessions may bind the same Workspace; different callers receive distinct Workspace IDs. Session is stable across managed attempts, but its portable format is only fixture-input-v1; replacement explicitly REBUILD_FROM_IMMUTABLE_INPUT. No LLM transcript, external checkpoint transfer or actual shared filesystem is assumed.
- **R-06 — interchangeable execution.** RuntimeAdapter is Worker-side. The in-JVM implementation computes a deterministic result; JavaSubprocessRuntime launches a real independent JVM with a fixed class and validated artifact reference, bounded 5-second wait and bounded output. No shell, arbitrary command, inherited environment or business-side effects. Both report Completion to same control-plane reducer, which independently checks expected typed result. The subprocess exercise runs from compiled class directory; it is not a general packaged Harness runner or production sandbox.
- **R-07 — observation unchanged.** M8 A2A projection uses same Task event stream; WorkerRebound advances task revision without creating a protocol Task or a new logical Inbox. A live stream observes the working rebound, artifact, then terminal state. Repeated claim/reclaim/complete does not create another business result.

## Persisted model / consistency

| Table | Ownership / key |
|---|---|
| cp_worker_slot | tenant+worker PK, head registration scoped FK |
| cp_worker_registration | registration UUID, tenant/worker/generation and instance key unique, runtime kind/version and liveness sequence |
| cp_workspace | workspace UUID, tenant+owner+seed unique, READ_ONLY |
| cp_runtime_session | one fixture session per Control Task, workspace FK and context format |
| cp_worker_execution_binding | immutable binding UUID, one per attempt, registration/session, claim key unique per registration, predecessor unique, profile/kind/version/recovery mode; separate execution heartbeat sequence |
| cp_attempt / cp_task_event | existing execution lease, epoch and independent task revision, EXPIRED predecessor, WorkerRebound event |
| cp_artifact / cp_inbox | final result and distinct recipient delivery |

Registration/claim serialize on worker slot. Reclaim and runtime events use attempt then child Task locking (same order as completion); old registration expiry checked under row share lock. Same logical task remains the fact source. Unique constraints and transactional validation are jointly used; no DB mutation by the runtime. A successor lease fences control-plane state, not arbitrary external side effects.

## Interfaces

[OpenAPI 0.9.0](../api/m9.openapi.yaml), extends prior M1–M8 contracts:
all endpoints below under `/v1/worker-gateway`, Worker bearer required.

| Path (POST) | Behavior |
|---|---|
| /registrations | Register or replay live instance |
| /registrations/{registrationId}:heartbeat | Renew registration; sequence fenced |
| /registrations/{registrationId}/leases:acquire | Idempotent acquire with claimKey; envelope contains Lease + WorkerBinding |
| /registrations/{registrationId}/leases:reclaim | New attempt with expected predecessor epoch, same task/session/workspace |
| /registrations/{registrationId}/leases/{attemptId}:heartbeat | Independent lease heartbeat |
| /registrations/{registrationId}/leases/{attemptId}:release | Explicit lease expiry, logical resource only |
| /registrations/{registrationId}/leases/{attemptId}/events | Scoped completion; exact receipt replay |

M1 default uses registered gateway. The older `/v1/worker-leases:acquire?profile=m1` is disabled (403) when `poc.worker-gateway.required=true` (default). Explicit `POC_WORKER_GATEWAY_REQUIRED=false` enables legacy compatibility; M1–M8 historical tests select that setting. Already-created unregistered legacy attempts may finish via old API, but cannot claim a managed successor. Managed event intake always enforces matching registration regardless of flag. Legacy `graph-v1` / `governed-v1` remain specialized, not included in M9's read-only reclaim. Schema changes are additive PoC DDL, not production migration.

## Acceptance

Run isolated embedded PostgreSQL, actual Spring HTTP/SSE and Java subprocess:

```sh
mvn -Pembabel test
```

**Verified 2026-12-29 15:18 CST**: Maven 3.9.12, Java 25.0.5.1, Spring Boot 4.2.0, PostgreSQL 14.25. **58 tests, 0 failures, 0 errors, 0 skipped, BUILD SUCCESS**. Six new integration tests, prior M1–M8 regression. No paid model API. The failure injection sets database deadlines to the past instead of waiting for 60 seconds; all actual HTTP paths still run.

| Scenario | Observable result |
|---|---|
| AC-01 registration authorization / reconnect | Agent token and unsupported runtime rejected; exact register/heartbeat replay stable, gap rejected, expired registration cannot revive, fresh instance increments generation |
| AC-02 concurrent lease + capacity | Four same-key concurrent calls → one attempt/binding/session; different key at capacity 409, later task pending; legacy managed completion denied, exact event replay returns original receipt |
| AC-03 sharing only within scope | Different same-owner Tasks use different Sessions but same read-only Workspace; different caller has different Workspace; artifacts survive completion |
| AC-04 live A2A Task runtime switch | Worker A computes but cannot submit after registration expiry while execution lease still live; B reclaims epoch 2, real Java subprocess produces result, same IDs for Task/Session/Workspace; old results rejected, stream emits rebound and final artifact, one Inbox |
| AC-05 independent lease TTL + explicit release | Registration heartbeat does not renew execution; lease heartbeat replay has same deadline; expired lease cannot renew; release then successor epoch 3; one final artifact |
| AC-06 concurrent recovery / no effect bypass | Two eligible registrations race for one expired attempt; one succeeds, other 409; generic recovery of a graph legacy attempt rejected |
| AC-07 restart | Two actual control-plane restarts on retained DB; B reclaims A and completes, exact terminal receipt replays after B expires; one Session, Workspace, artifact and Inbox, two attempts/bindings |
| AC-08 existing paths | M3 governed unknown effects, M7 outbound unknown outcomes, M8 inbound dedup/SSE/Inbox remain covered by previous tests |

## Limits / next decision

This is a pull-based, logical lease and metadata binding PoC for read-only M1, not production scheduling, real OS sandbox, remote process supervision, resource budgets, generalized checkpoint migration, automatic expiry scanner, distributed exactly-once, or business authorization. No actual file access or Workspace GC is implemented. Fixture Worker tokens authenticate principal, not a production per-instance mTLS credential. Claim replay does not authorize repeated physical execution; production Worker would check lease state and use cancellation/reconciliation. Capacity is one logical managed lease, not proof of process resources. The graph and governed profiles deliberately keep their earlier specialized behavior.

Suggested M10: adapt the graph execution profiles to the same Gateway with separate read-only and remote-effect recovery rules; then integrate a real Harness adapter (e.g., DSH or AgentScope Java) behind the port, explicitly checking Session/checkpoint format compatibility before claiming transparent resume. Keep intelligence-plane planner, Agent Message Gateway and Control Task APIs unchanged.
