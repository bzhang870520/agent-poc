# M12 — Native completed-turn checkpoint, Session continuity and Workspace revision

Extends [M11](implementation-m11.md). M11 verified **logical Session continuity with a fresh native Agent each time**. M12 tests actual native context restoration, under a new fenced lease, from bytes committed by a previous completed turn. This is not mid-tool / in-flight LLM resumption or transparent state conversion between Harness implementations.

## Boundaries

- Control Task/TaskGraph: business execution and closure, unchanged. A logical Session is not the runtime's native state representation; Workspace is a separately scoped logical resource, not a copied state directory. The read-only fixture Workspace has a monotonic revision (initial 1). Only tests simulate revision changes in PostgreSQL; there is no general Workspace mutation or distributed filesystem API yet.
- Worker owns native serialization and restore. The Control Plane handles opaque bytes, exact compatibility, scope and SHA-256; it does not deserialize native messages, run an agent, or interpret a checkpoint as authority. AgentScope 2.0.5 owns its native agent state through the real `JsonFileAgentStateStore`; the M12 format ID is **our fixture contract**, not a vendor cross-version wire format.
- A checkpoint marks a **completed local read-only turn**. It is not a Task completion, approval, receipt for a business write, or proof of an external effect. M3 write-target reconciliation and M7/M10 known remote dispatch observation are unchanged. Missing/uncertain remote dispatch still fails closed.
- One immutable checkpoint per attempt, max 64 KiB decoded bytes. Exact same-content publication under the still-live lease returns the original descriptor; conflicting bytes or a stale lease do not create or advance state. Historical checkpoints are retained in this fixture, not garbage-collected. New attempts select only their immediate predecessor's checkpoint; absent compatible state means safe read-only rebuild, not implied native-state continuity.

## Contract and lifecycle

```mermaid
flowchart TD
  A[AgentScope JVM A: completed tool turn] --> P[Live lease POST native checkpoint]
  P --> DB[(PostgreSQL descriptor + native bytes)]
  DB --> S[Control Plane: fenced reclaim]
  S --> C{Exact format/runtime/version + same input and Workspace revision?}
  C -->|yes| R[RESUME_COMPATIBLE_CHECKPOINT]
  C -->|no: read-only local| B[REBUILD_FROM_IMMUTABLE_INPUT]
  R --> G[Current replacement lease GET + digest check]
  G --> N[AgentScope JVM B: restore actual native agent_state.json]
  N --> H[Historical observation; no tool replay]
  B --> X[Fresh compatible Runtime, re-execute read-only fixture]
  H --> T[Existing CP Completion / one Inbox]
  X --> T
```

`cp_session_checkpoint`: checkpointId, source attempt and epoch, logical Session, Task, Workspace and revision, runtime kind/version, format ID, canonical immutable input digest (capability/version, original input reference, graph/node, ordered typed artifact ID/version/content), content SHA-256, opaque native bytes. The control plane computes input scope from its own records, not the caller's claims. The immutable binding stores selected Workspace revision and optional checkpoint reference; the database check ties that reference to the compatible-resume mode. No payload is included in normal bindings or A2A/Task responses.

- POST `/v1/worker-gateway/registrations/{registrationId}/leases/{attemptId}/checkpoint` with lease epoch, bound Workspace revision, format, SHA-256 and Base64. Only current authenticated AgentScope local-graph read-only attempts may publish. The transaction locks Worker slot, attempt, Task and current Workspace revision; current capability checked again.
- Reclaim increments epoch as before. Same logical Task/Session/Workspace. The pinned runtime (AgentScope Harness 2.0.5) and exact format `agentscope-json-file-state@2.0.5-v1` are necessary but insufficient: source attempt/epoch, immutable GraphWork digest, Session, Task, Workspace ID and revision must all match. DSH 0.4.0-rc.1 has no native import registered, so it does not receive AgentScope state. The old lease is fenced.
- GET on the replacement attempt with its `leaseEpoch` returns selected descriptor and exact bytes only while current lease is live, matched to that Worker, the current catalog and current Workspace/input scope. Recheck payload digest; changed or corrupted content fails closed. No-store response, no global checkpoint endpoint. The worker independently checks descriptor/lease compatibility and digest before use.
- Recovery mode is a *selected plan*, not a proof restoration succeeded. The normal M10 AgentScope adapter explicitly rejects a binding that selects native resume; the checkpoint-aware bridge must load and successfully use it. Control Plane trusts the authenticated fixture Worker for execution evidence and independently accepts only the expected typed result / valid lease. No cryptographic attestation.

## Actual AgentScope persistence validation

Pinned source: [agentscope-core 2.0.5 source artifact](https://repo.maven.apache.org/maven2/io/agentscope/agentscope-core/2.0.5/agentscope-core-2.0.5-sources.jar) (see `JsonFileAgentStateStore`, `ReActAgent` automatic save/load of `agent_state`) and [agentscope-harness 2.0.5 source artifact](https://repo.maven.apache.org/maven2/io/agentscope/agentscope-harness/2.0.5/agentscope-harness-2.0.5-sources.jar). The JSON file store itself only locks within one JVM; **no shared writable native file directory across workers**.

The optional `AgentScopeCheckpointRuntime` launches fixed JVMs with a fresh private state and workspace directory, environment cleared, no shell interpolation, bounded input/response and 30-second process timeout. Harness tools, web, filesystem, shell, memory, transcript and compaction disabled except for the one fixed fixture tool. Process A executes a real HarnessAgent offline tool turn; its assistant message includes a fresh random marker and real tool observation. The bridge exports only the actual native `agent_state.json` after completion, verifies size and digest, and deletes the temporary directory. The marker is not in GraphWork, Workspace, system prompt, new user prompt or a separate restore field.

After A exits, commit bytes to PostgreSQL; the CP application is closed and restarted using the same database. Expire A's registration/attempt and claim replacement B. B uses a new JVM, fresh directory and actual `JsonFileAgentStateStore` with recovered bytes. Its **one** scripted model request must contain the earlier completed assistant marker and historical ToolResultBlock with the previous tool output; B returns the observation without invoking the fixture tool. The test compares markers and distinct process IDs, not just Session IDs or equal outputs. The original attempt never submits a valid completion. B completes once; exact completion retry is idempotent, and a further CP restart reads the completed Task and persisted resume binding.

| Case | Observed / required behavior |
|---|---|
| Same AgentScope version, same revision & typed input | two JVMs, CP restart, original 2 model rounds / 1 tool call; recovered 1 round / 0 calls; matching historical marker and typed result |
| AgentScope → DSH | existing actual DSH test now starts with a committed AgentScope native checkpoint; no compatible selection or payload load, DSH freshly executes 2 scripted rounds / 1 tool, stable logical IDs |
| Changed Workspace revision | same runtime cannot import old state, revision 2 binding rebuilds from immutable input; GET of old state denied |
| Invalid format or bytes | unsupported format / bad SHA rejected; conflicting publication rejected; deliberate stored-content corruption produces 409 on load; altered payload rejected by Worker |
| Expired original lease and scope | late publication rejected even if digest matches; other Worker cannot load; closed replacement cannot load |
| Task closure | exactly two attempts, one logical Session, one Workspace, one Inbox; no replayed read-only tool on compatible resume |

No paid LLM calls. Native completed-turn recovery is not durable mid-call execution, multi-writer distributed memory, general checkpoint schema migration, production tenant security, durable file mount, artifact retention/encryption or exactly-once external effect. In production, keep encrypted native state outside general Task metadata, cap HTTP request bodies, define retention and explicit compatible adapter registration; Workspace needs real immutable revisions and atomic binding semantics. M12 uses synthetic bytes only.

**Verified 2026-12-29 16:24 Beijing time:** full Java suite **64 tests, zero failures / errors / skips (BUILD SUCCESS)**; Node suite **4 tests, all passed**. The actual restart test recovered the historical marker and observed 1 tool call before the checkpoint, 0 after native restore. The DSH comparison ran the actual pinned AgentLoop and produced the same typed result with 16 session events, one tool call (safe rebuild). A targeted repeat of the DSH test additionally checks a delayed checkpoint publication under a still-live registration but fenced execution lease.

## Reproduce

```sh
cd dsh-worker
npm ci --ignore-scripts --no-audit --no-fund
npm test
cd ..
mvn -Pembabel,agentscope,dsh -Dpoc.dsh.node="$(command -v node)" test
```

JDK 25, Maven 3.9.12, Node 24.24.0, PostgreSQL 14.25 embedded in isolated Linux x86_64. Optional profiles are required for actual Harness integration, default CP remains independent of optional libraries. [OpenAPI 0.12.0](../api/m12.openapi.yaml): 43 paths and 66 schemas, local schema references checked.

## Next decision

M13: separate logical Workspace bindings from physical resource/version ownership, lifecycle and concurrency; demonstrate shared read-only resource across Sessions with isolated writable layers and revision-conditional promotion, and leave external business effects under the existing approval/target ledger contract.
