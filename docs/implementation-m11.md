# M11 — Real AgentScope Java / DeepSeek Harness cross-runtime validation

Status: business-neutral PoC, extends [M10](implementation-m10.md) with a second actual Harness implementation. It validates a real Java-to-Node execution seam and a same-node rebuild, not an opaque checkpoint migration, provider performance benchmark, full DSH application integration, or production deployment.

## Why this slice

Our Control Plane owns admission, capability resolution, TaskGraph, worker/lease binding, permission and outcome. Neither Harness owns the enterprise Task identity. Adding a second native runtime must not require a new Task, A2A or Agent Message Gateway API.

Pinned upstream:
- AgentScope Java 2.0.5 (M10) actual HarnessAgent.
- [DeepSeek Harness v0.4.0-rc.1](https://github.com/deepseek-ai/deepseek-harness/releases/tag/dsh-v0.4.0-rc.1), immutable release published December 26, 2026; tag commit a27af8b2726eccfcbdbffc1c79b5100248bb81bc. [SAFETY.md](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.4.0-rc.1/SAFETY.md) identifies developer-preview status and sandbox limitations.
- [Published AgentLoop testkit](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.4.0-rc.1/packages/test-support/agent-loop-testkit/README.md): driver creates real production Agents and mounts the production loop for testing. This is deliberately a narrow in-process plugin composition in a **separate isolated Node worker**, rather than a supported DSH CLI application launcher. Relevant packages are actual npm artifacts, pinned by `dsh-worker/package-lock.json`.

## R-01 — stable Worker Runtime port

```mermaid
flowchart TD
  T[Control TaskGraph / validated capability] --> G[Registered Worker Gateway]
  G --> B1[Attempt epoch 1 / AGENTSCOPE_HARNESS]
  G --> B2[Attempt epoch 2 / DSH_HARNESS]
  B1 --> J[Java HarnessAgent / scripted Model + fixture tool]
  B2 --> N[Fixed Node ESM subprocess / DSH production AgentLoop]
  J --> E[Validated typed Completion]
  N --> E
  E --> T
  T --> I[Root artifact and Inbox]
```

- Extend approved fixture worker-05, DSH_HARNESS version 0.4.0-rc.1, GENERAL_AGENT type, `graph-local@1` only. Worker-03 AgentScope remains unchanged, as do existing remote-effect rules. DSH cannot claim graph-a2a or M1 work. Credential is optional fixture `POC_WORKER_DSH_TOKEN`; no secret is committed.
- `DshHarnessRuntime` is an optional worker-side implementation of the existing Java RuntimeAdapter. Java Control Plane never starts Node on its own. A selected Worker explicitly launches a fixed local Node executable/runner, passing only a bounded typed JSON envelope: protocol version, task/attempt/lease epoch, logical Session and Workspace, capability/version, immutable seed reference and GraphWork. No shell interpolation, no real credentials inherited, temporary HOME/DSH_HOME/TMPDIR, timeout 15 seconds, response bound. Node result repeats binding identity plus actual loop evidence. Java validates identity, epoch, version, output length, counts and terminal reason before returning the standard Completion; the Control Plane independently checks the expected typed result/lease.
- `dsh-worker/run.mjs` mounts official published DSH agent-loop-testkit minimal dependencies with native tool registry, no workingDirectory context, shell, filesystem tool, PTC, network provider, telemetry or persistence plugin. The production AgentLoop runs `agent.followup` and returns only after idle; no third-party model is called. One fixed `defineTool` read-only tool computes the bound node from immutable inputs. The scripted LlmAdapter emits one tool call on first request and reads the actual tool-role result on second request before emitting the final assistant message. Per model round it checks that precisely one fixture tool is visible and that session routing matches. Session event log must contain exactly one tool/call and one tool/result plus final assistant message and completed turn/end. Scope is disposed after the turn.
- Node rejects unsupported/remote capabilities and malformed or unbound GraphWork instead of trying to route it into another runtime. Only prepare, analyze-local, combine implemented; no dynamic command or arbitrary tool inputs. These are read-only test fixtures, not a sandbox for untrusted workloads. Installation uses `npm ci --ignore-scripts`. The lockfile is npm public registry only; no vendored upstream sources or node_modules in repo.

## R-02 — cross-runtime recovery vs checkpoint migration

The same planner-admitted Graph child first executes through the real AgentScope HarnessAgent (actual tool result, scripted model); response is deliberately not committed. Its lease expires. A DSH worker claims a successor. Task ID, graph/node identity, logical Session and read-only Workspace IDs, version and immutable inputs are unchanged; attempt/leaseEpoch increment and runtime binding changes. Stale AgentScope completion is rejected. DSH produces identical typed result, accepted once: one completed root, one logical Inbox and exact event replay.

Both Harnesses get **REBUILD_FROM_IMMUTABLE_INPUT** for this read-only slice. Session context_format remains fixture-input-v1. AgentScope uses a fresh in-memory state store; DSH uses actual in-memory Session events and no native checkpoint migration; logical Session ID equality and DSH session-routing check are not proof of native context compatibility. The physical temp directory is not a shared enterprise filesystem.

M3 governed side effects and M7/M10 A2A unknown-outcome dispatch remain separately reconciled; no DSH takeover for remotely executing nodes or approved external writes.

## Comparison and acceptance

| Actual integration dimension | AgentScope Java 2.0.5 | DSH 0.4.0-rc.1 |
|---|---|---|
| Process boundary | In-JVM actual HarnessAgent | External Node ESM worker, actual Cordis/AgentLoop |
| Runtime interface | RuntimeAdapter, bound GraphWork | Same RuntimeAdapter; versioned stdin/stdout envelope |
| Model seam | Template ScriptedModel | Custom LlmAdapter with streamed tool-call/result |
| Model rounds / real fixture tool calls | 2 / 1 | 2 / 1 |
| Evidence | actual ToolResultBlock consumed then final answer | actual Session tool/call + tool/result, final assistant message, completed turn/end, 16 events in the comparison |
| Session rebuild | Fresh memory, stable logical ID | Fresh real DSH Session, stable logical ID |
| Cost | No real model/API calls | No real model/API calls |

Not a throughput/latency or model-quality comparison; subprocess startup, model and state implementations differ.

**Verified 2026-12-29 16:01 Beijing time:** Java 25.0.5.1 / Maven 3.9.12 / Spring Boot 4.2.0 / PostgreSQL 14.25, isolated Linux x86_64; Node 24.24.0; pinned DSH actual published core libraries and AgentScope Java 2.0.5. **62 Java integration/unit tests, 0 failures/errors/skips, BUILD SUCCESS. Four Node tests, 0 failures/skips** (66 total), also passed after a fresh offline `npm ci --ignore-scripts` from the generated lockfile in a different temporary directory. The comparison logged 2 scripted rounds and 1 fixture tool call in each actual Harness, DSH 16 session events, and identical result/scope.

### Reproduce

Requires JDK 25, Maven and compatible Node (tested v24.24.0, pinned library's supported Node line). In the repo root:

```sh
cd dsh-worker
npm ci --ignore-scripts --no-audit --no-fund
npm test
cd ..
mvn -Pembabel,agentscope,dsh -Dpoc.dsh.node="$(command -v node)" test
```

Optional profile `dsh` adds Java bridge and comparative test sources; the comparative test intentionally also requires `agentscope`. Use both profiles together. On restricted systems, pass Mockito's documented javaagent explicitly as Surefire argLine. Regular M1–M10 tests remain intact; M5 paid live IT is not selected.

| Acceptance | Observable result |
|---|---|
| AC-01 actual Node tool loop three nodes | Node tests run the actual DSH loop for prepare, local analyze and combine, one tool call and two scripted model rounds each; valid final result, completed turn |
| AC-02 invalid/remote input | Reject remote capability and missing/incorrect inputs or traversal session IDs; fail closed with no result |
| AC-03 actual cross-Harness switch | Same graph/node/input, control Task/Session/Workspace stable, epoch 1→2. AgentScope and DSH both execute actual tool round, identical result, DSH receives original logical session ID |
| AC-04 stale events and scope | DSH remote profile rejected; stale AgentScope event rejected, DSH completion accepted once, replay stable; two attempts, one Session/Workspace/root Inbox |
| AC-05 prior regressions | Existing M1–M10 authorization, planning, graph patch, A2A durability, managed recovery and actual AgentScope integration remain covered |

[OpenAPI 0.11.0](../api/m11.openapi.yaml) changes only accepted runtime/version enumerations; path count unchanged, local schema refs verified. Control Plane Java application remains able to build without Node in its default profile; only optional DSH worker integration requires Node.

## Next decision

M12 should formalize native Session/checkpoint compatibility and durable state/Workspace binding separately from the execution lease. For example, register a runtime-owned checkpoint descriptor (format/version/hash/scope), choose exact-compatible resume vs rebuild with independent effect reconciliation, and verify it across restarts. A later native session storage adapter can use the same logical identity with explicit compatibility and retention rules. Do not assume a DSH JSONL/transcript or AgentScope state is interchangeable.
