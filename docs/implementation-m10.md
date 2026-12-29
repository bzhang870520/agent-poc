# M10 — Managed TaskGraph and actual AgentScope Java Harness adapter

Status: Java PoC extension of [M9](implementation-m9.md), [M8](implementation-m8.md), and [M7](implementation-m7.md). No business data, production deployment, paid model or external effect execution.

## Why and boundary

M9 proved registered Worker Gateway for a single read-only M1 capability. M10 makes Graph children follow the same registration, capacity, lease and session/workspace model. The control-plane graph remains authoritative; the runtime executes only the node selected by the validated capability binding. Local deterministic work may be rebuilt, while remote work may only be observed after an authoritative known remote Task/terminal receipt; lease expiry does not establish absence of a remote effect.

[AgentScope Java v2.0.5](https://github.com/agentscope-ai/agentscope-java/releases/tag/v2.0.5) is an actual published harness. Reference [Agent docs](https://java.agentscope.io/v2.0.5/en/docs/building-blocks/agent) and Maven Central [agentscope-harness 2.0.5](https://repo.maven.apache.org/maven2/io/agentscope/agentscope-harness/2.0.5/agentscope-harness-2.0.5.pom). The optional profile links the real binary, not an imitation class. AgentScope's HarnessAgent is instantiated behind RuntimeAdapter; it runs a real tool invocation and model/tool loop with a deterministic custom Model (no model provider, zero real LLM calls). This tests integration seams, not model quality.

```mermaid
flowchart TD
  A[Inbound Agent Message Gateway] --> T[TaskGraph / GOAP or fixed graph]
  T --> WG[Worker Gateway / trusted registration + profile]
  WG --> L[graph-local@1]
  WG --> R[graph-a2a@1]
  L --> D[In-process ToolRuntime]
  L --> H[AgentScope HarnessAgent 2.0.5]
  H --> M[Scripted Model + bound read-only tool]
  R --> A2[Outbound A2A WorkerClient]
  A2 --> J[M7 durable journal]
  J --> P[Registered remote peer / same remote Task GetTask]
  D --> E[Validated completion reducer]
  H --> E
  A2 --> E
  E --> T
  T --> O[Root artifact / Agent Message Gateway Inbox]
```

## R-01 — RuntimeProfile and WorkerType

| Approved kind | Worker principal fixture | Type | Profiles |
|---|---|---|---|
| IN_PROCESS_TOOL v1.0.0 | worker-01 | TOOL_EXECUTOR | read-only-validation@1, graph-local@1 |
| JAVA_SUBPROCESS v1.0.0 | worker-02 | TOOL_EXECUTOR | read-only-validation@1 |
| AGENTSCOPE_HARNESS v2.0.5 | worker-03 | GENERAL_AGENT | graph-local@1 |
| A2A_OUTBOUND v1.0.0 | worker-04 | GENERAL_AGENT | graph-a2a@1 |

Registration reports supportedProfiles and primary runtimeProfile. Claim may explicitly select an approved profile; omission uses primary. Query filters M1, local Graph capabilities (prepare/local analyze/combine), remote Graph capabilities (analyze/validate) before locking and issuing a lease. Profile cannot be self-granted, and claimKey cannot switch profiles. All same M9 capacity, heartbeat sequence, current registration and attempt rules remain.

M10 default requires managed claims for both M1 and graph-v1. M3 governed write remains its distinct authorized path. Explicit compatibility mode `POC_WORKER_GATEWAY_REQUIRED=false` preserves historical fixture paths for legacy regression. Pre-M10 existing attempts retain their original interface; managed attempts never use legacy completion/recover bypasses. New Worker tokens are optional fixture configuration `POC_WORKER_HARNESS_TOKEN` and `POC_WORKER_REMOTE_TOKEN`; never store real credentials.

## R-02 — Graph Session and Workspace

The GraphWork contains immutable typed input artifacts and graph/node identity; gateway retains exact capability/version and existing resolver/policy checks on claim/completion. Each scheduled child creates its own logical Session, but same-scoped immutable seed shares the read-only Workspace. Same task's safe replacement keeps Session/Workspace IDs and creates a new WorkerBinding/Attempt/epoch increment. Completed sibling nodes and root graph state are not recreated. Reclaim of a local planner node revalidates current capability revision.

## R-03 — the real Harness integration contract

- RuntimeAdapter is worker-side only. The Control Plane does not link AgentScope APIs in the default build; optional `agentscope` Maven profile adds version 2.0.5 and adapter sources.
- `AgentScopeHarnessRuntime` constructs a real HarnessAgent, registers one fixed `fixture_graph` tool over the bound GraphWork; custom Model emits one ToolUseBlock and then consumes the actual ToolResultBlock to form the final response. The result is validated again by the existing Control Plane typed fixture reducer. The tool explicitly returns a TextBlock inside ToolResultBlock rather than assuming framework JSON serialization of a string preserves the wire contract.
- RuntimeContext sessionId is the stable logical Session ID from WorkerBinding. Agent state is fresh in-memory and physical workspace is an isolated temporary directory, cleaned after execution. No transcript/checkpoint migration or actual shared Workspace file mounts. Disabled shell, filesystem/web tools, memory hooks, transcript/session persistence, default/dynamic skills, subagents, compaction, meta-tool/task-list and tracing. No provider extensions configured; actual agent/model seam tested with scripted responses only.
- A local expired Worker can switch from the direct tool runtime to the actual Harness on the same node, using REBUILD_FROM_IMMUTABLE_INPUT rather than claiming to restore opaque native state.

## R-04 — managed remote journal and recovery

M7 A2AWorkerClient uses the matching registered Worker on `GET /v1/executions/{id}/a2a`, `:begin`, `:observe` by passing `X-Worker-Registration` to Control Plane only (not to remote peer). Attempt/Task lock, registration scope, profile, liveness and lease epoch are validated together; managed calls without registration are denied. M7 legacy `:recover` cannot create unmanaged successor for a managed attempt.

Worker Gateway reclaim for graph-a2a requires expired registration or lease, plus an existing durable journal state KNOWN or COMPLETED. Replacement mode REMOTE_OBSERVE_ONLY, stable remote identity and original messageId; never issues another Send permit. Known task uses GetTask, completed journal yields stored receipt. UNKNOWN, BLOCKED or missing journal fail closed, including worker loss before an observed initial reply. A missing journal is intentionally not auto-reclaimed in this increment. No implicit remote cancellation or unsupported peer dedup. M3 effects continue to require independent business reconciliation.

## Interfaces and acceptance

[OpenAPI 0.10.0](../api/m10.openapi.yaml) evolves M9 claims/registration/bindings and A2A journal header; no new business-facing Task or Agent Message Gateway API. Schema only expands fixture enumerations, preserving old rows; not a production migration. YAML parse / all local schema refs checked: 42 paths, 63 schemas.

Run:
```sh
mvn -Pembabel,agentscope test
```
**Verified 2026-12-29 15:35 Beijing time:** Java 25.0.5.1 / Maven 3.9.12 / Spring Boot 4.2.0 / PostgreSQL 14.25 on isolated Linux x86_64; actual AgentScope Harness 2.0.5. **61 tests, 0 failures, 0 errors, 0 skipped, BUILD SUCCESS.** Three new integration tests; prior M1–M9 suite passed. Initial Harness run exposed JSON quoting in its tool-result converter, corrected by returning the framework ToolResultBlock explicitly; final actual run passed 2 scripted rounds / 1 fixture tool call and the root completion. Ordinary test excludes the opt-in paid M5 live IT. Cloud environment uses TCP-only embedded PostgreSQL (`unix_socket_directories=""`) so the fixture needs no Unix-domain socket; DB engine and JDBC/transaction assertions unchanged. On restricted environments Mockito can be started with its documented javaagent via Surefire argLine instead of relying on self-attach.

| Scenario | Expected evidence |
|---|---|
| AC-01 managed Graph routing | Inbound A2A graph; local prepare only, then two remote nodes; local cannot claim remote, remote cannot claim local; final combine yields exactly one root Inbox; Graph children managed, Session per child and same scoped workspace |
| AC-02 expired remote registration with known Task | One SEND, GET response failure, new registration/epoch, same control/remote Task/session/workspace; no legacy recover/bypass; GET only, final receipt; sibling remote and combine still complete |
| AC-03 initial send response unknown | One SEND, UNKNOWN, no second Send on advance, replacement registration cannot reclaim, no extra attempt or Inbox, root remains working |
| AC-04 actual Harness rebind | A planner-admitted local graph node initially bound to direct tool, expire lease, rebind to AGENTSCOPE_HARNESS; same Task/Session/Workspace, epoch 2; actual HarnessAgent consumes 1 real fixture tool call / 2 scripted model rounds, identical typed result, stale event rejected, one root completion |
| AC-05 prior regression | M1–M9 governance, planning, M6 patch gates, M7 legacy durable A2A, M8 inbound SSE/Inbox, M9 registered Worker recovery |

## Limits and next step

This remains a synthetic read-only PoC. No full production Harness lifecycle, networked paid model, opaque checkpoint transfer, real Workspace file service/sandbox or cross-provider semantic equivalence claims. Worker registration and liveness are fixture credentials/profile allowlist; implementation uses pull HTTP, not production distributed scheduling.

Suggested M11: add a second genuine Harness adapter (DSH) against the same typed Runtime contract, compare Session/checkpoint and Tool/permission seams; make format compatibility/explicit rebuild decision visible instead of equating different Harness state stores. Do not change Control Task or Agent Message Gateway contracts merely to adopt a specific runtime.
