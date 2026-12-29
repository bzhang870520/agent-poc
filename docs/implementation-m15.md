# M15 — Explicit Task termination, Worker stop and effect reconciliation boundary

Extends [M14](implementation-m14.md). A Task is not a model turn, transport stream, process or Workspace. Previously a revoked or expired shared grant prevented use but left accepted/running Tasks unresolved. M15 adds explicit terminal disposition and a real monitored local subprocess stop fixture.

## State and authority

| State / operation | Meaning |
|---|---|
| ACCEPTED | Queued, no effective execution yet |
| RUNNING | Managed attempt or graph root admitted; not proof of process liveness |
| CANCELED | Authorized caller requested local Task close. Dispatch is consumed and running attempts logically fenced. Does not assert physical process exit or undo prior published artifacts |
| FAILED | Task owner explicitly disposes an M1 task after a verified expired/revoked Workspace grant or expired current execution lease/registration (instead of reclaim) |
| COMPLETED | Existing validated result, artifact and Inbox semantics |
| RECONCILING | Existing governed-action state; an external effect may exist, handled by specialized reconciliation. Remote A2A journal state is independent |
| AUTHORITY_LOST | Read-only Worker control signal for a running attempt when its Workspace grant is invalid, before an explicit terminal disposition; not a stored Task state |

Only Task owner (authenticated caller) can perform a new termination or read its receipt. Workspace owner can revoke the delegated grant but cannot impersonate the delegate as Task owner. The new control-plane receipt stores operation key, expected and terminal Task revision, final state/reason, number of running attempts fenced and canceled graph children. One row per root/standalone terminal disposition. Exact replay of the original command returns the same receipt without another event; changed key/revision/reason conflicts.

- `POST /v1/tasks/{taskId}:cancel` — expectedRevision + operationKey; REQUESTED -> CANCELED.
- `POST /v1/tasks/{taskId}:dispose` — expectedRevision + operationKey + reason WORKSPACE_AUTHORITY_LOST / LEASE_EXPIRED. Database authority/lease predicates are required; a still-active grant or live lease cannot be mislabeled failed. Local standalone M1 only. This is explicit disposition, not an automatic deadline scheduler. Queued invalid delegations are skipped; running invalid delegation emits an AUTHORITY_LOST status signal and cannot heartbeat or complete. Owner can then close the task. Existing authorized lease reclaim remains available until termination wins.
- `GET /v1/tasks/{taskId}/termination` — authorized recorded terminal receipt; no receipt for unrecorded direct graph child (see root).
- `GET /v1/worker-gateway/registrations/{registrationId}/leases/{attemptId}/status?leaseEpoch=…` — current Worker control signal, no renewal. Scope is matching current registration, Worker, attempt and epoch. Expired registration/invalid response must be treated as no permission by the monitored fixture.

## Transaction and graph scope

```mermaid
flowchart TD
  A[Owner cancel or verified failure] --> K[Lock dispatch / running attempt / Task]
  K --> Q{External effect boundary?}
  Q -->|governed or remote graph attempt started| E[Reject generic termination; keep reconciliation evidence]
  Q -->|safe local or no remote attempt yet| T[Commit terminal Task + event + receipt]
  T --> F[Fence attempt, consume dispatch, free logical Worker capacity]
  F --> S[Worker polls control status]
  S --> P[Actual fixture child stopped / stale result discarded]
  T --> V[A2A projection and existing stream terminal status]
```

Standalone M1 lock order dispatch -> attempts -> Task; shared delegated authorization uses the established Task/delegation order. New completion competes with termination on the same Task/attempt lock; exactly one terminal change can win. The terminal event and attempt fence commit together with the receipt. A late completion, staging promotion, heartbeat or reclaim cannot produce new results. Existing exact completion receipt replay remains read-only. A terminated attempt is logically CANCELED/FAILED; prior EXPIRED attempts remain historical. Workspace ID, immutable checkpoints, private stages and previous publications are retained, not automatically deleted or rolled back. Task result/Inbox is created only by valid completion.

Graph root cancellation is supported **before any remote attempt starts** (including fixed A2A graph with remote nodes only waiting/queued). Hold root lock, then NOWAIT lock dispatch, child attempts and child Tasks to avoid the reverse-order deadlock with in-flight child completion or claim; busy graph returns 409, no partial update. Preserve completed children and immutable artifacts, cancel outstanding admitted children, report unscheduled nodes as CANCELED without inventing Tasks, emit root terminal event. Individual local child cancellation is refused: disposition is at root coordination boundary. If any external-capability attempt ever started or an outbound dispatch journal exists, generic graph cancellation refuses; this is conservative even if a remote result was already observed. Governed-action Task generic cancellation/disposition also refuses; existing M3 target ledger/approval and M7 durable outbound journal paths stay independently reconciled. Neither remote cancellation requests nor business compensations are invented.

## Actual local stop and A2A

The fixed Java fixture subprocess has a bounded slow test mode, no arbitrary command. The monitored worker-side adapter polls the authenticated status endpoint through a fixture client in the integration test, keeps an independent ProcessHandle, stops the child when the lease is fenced, waits for confirmed exit, and discards result. Test asserts the child was alive before cancellation and is no longer alive afterward. No claim that the Control Plane can kill arbitrary remote processes: native DSH/AgentScope process supervision, production authenticated status client, container/OS isolation and unreachable Worker handling remain separate. Status reads do not heartbeat. A Worker that disconnects cannot be forced to acknowledge physical stop by this service; its stale result is nevertheless fenced.

A2A 1.0 inbound `POST /tasks/{taskId}:cancel` now uses the owner-scoped Control Task lifecycle for local/never-dispatched graph Tasks. No internal operation ID or revision exposed as a protocol field. Terminal/reconciliation/busy conflict returns TASK_NOT_CANCELABLE; GetTask remains canonical. Existing active SSE subscription receives one terminal statusUpdate, no artifactUpdate, and closes; transport disconnect still never cancels Task. Replaying the original messageId returns the same canceled Task. No new Inbox result. Nonterminal external work remains working/reconcilable, not falsely CANCELED.

## Acceptance

| Case | Observable result |
|---|---|
| Queued and running local cancellation | Queued never acquired; stale revision/other caller denied; own exact operation replay stable; actual slow child exits after status poll, old stage/heartbeat/completion rejected, logical capacity reusable |
| Completion vs cancel race | Concurrent operations one 200 / one 409; exactly one terminal event, either one result/Inbox or one cancellation receipt, never both |
| Lost authority / lease failure | Revoked queued/running delegated tasks explicitly disposed by delegate Task owner; authority-lost signal before disposition, FAILED afterward; expired lease can be disposed, live one cannot; old recovery denied |
| Inbound A2A cancellation | Existing SSE terminal CANCELED and closes, no artifact, canonical GetTask and same-message replay, terminal subscribe/cancel rejected |
| Graph safety | Before external dispatch, completed prepare artifact retained; queued remote children and waiting nodes canceled, no remote dispatch or root Inbox. Running local child fence tested. Concurrent held child attempt lock returns 409 without deadlock, retry succeeds |
| External effect boundary | M7 unknown SendMessage retains journal/working Task and declines both native/A2A cancel. M3 target write committed with lost acknowledgment declines generic cancel, then specialized reconciliation confirms the one original write |
| Durable receipt | Control Plane restart on same PostgreSQL reads CANCELED and returns same receipt; delayed completion rejected, no duplicate event or output |

[OpenAPI 0.15.0](../api/m15.openapi.yaml): 56 paths / 81 schemas, local references checked. Fixture-only. No actual third-party business-system calls, no paid model call, no general timeout scheduler, process tree orchestration, external compensation, real filesystem sandbox or automatic resource deletion.

**Verified 2026-12-29 16:53 Beijing time:** **79 Java tests**, zero failures/errors/skips (BUILD SUCCESS); **4 Node tests**, all passed. The actual process-stop test observed an alive child before cancel and exited ProcessHandle afterward, fenced stage, and immediate logical capacity reuse. The graph, external-effect, A2A SSE, restart, authority-loss and concurrent completion/cancel acceptance tests all passed.

## Reproduce

```sh
cd dsh-worker
npm ci --ignore-scripts --no-audit --no-fund
npm test
cd ..
mvn -Pembabel,agentscope,dsh -Dpoc.dsh.node="$(command -v node)" test
```

Isolated Linux x86_64; JDK 25.0.5.1, Maven 3.9.12, Spring Boot 4.2.0, PostgreSQL 14.25, Node 24.24.0. M1–M14 regressions included.

## Next decision

M16: durable lifecycle sweeper/reaper and reference-aware resource reclamation. Use database time and compare-and-swap on Task/lease state; distinguish expired recoverable attempts from user-authorized terminal disposition. Preserve committed result/checkpoint/Workspace evidence while reclaiming unreferenced staging/scratch, and keep external unknown effects in reconciliation rather than a timeout-driven false terminal state.
