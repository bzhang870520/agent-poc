# M13 — Shared Workspace snapshots, private write layers and conditional Artifact promotion

Extends [M12](implementation-m12.md). M9–M12 established logical Workspace identity and revision pins; M13 makes the resource/version boundary executable. Two independent Sessions can share the same immutable resource snapshot. A live Worker lease and possession of a Workspace ID **do not grant write access**.

## Domain boundaries

| Object | Responsibility |
|---|---|
| Workspace | Logical resource collection owned by tenant + caller principal + immutable seed reference; current revision is a monotonic head |
| Session / WorkerBinding | Separate logical context and execution attempt; exact Workspace revision pinned at acquire/reclaim; shared snapshot access remains READ_ONLY |
| WorkspaceWriteGrant | Owner explicitly grants one internal output path, specific Task/Session/Attempt/epoch/base revision; no extra business permission |
| Private write layer / Stage | Worker-local scratch directory, then immutable attempt/grant-scoped staged bytes in PostgreSQL; not visible in published snapshot |
| Workspace file Artifact | Immutable version ID and SHA-256 for a file, path identity is (workspaceId, path); each publication increments Workspace head |
| Task result Artifact / Inbox | Existing cp_artifact and cp_inbox remain independent, created by validated Task Completion |
| Sandbox / external business effect | Not provided by the Workspace layer; explicit M3 target approval/conditional write and M7 remote effect reconciliation remain unchanged |

The fixture accepts only **inputs/seed.txt** as the initial immutable resource and **outputs/[A-Za-z0-9_-]{1,64}.txt** targets. The seed contains bytes of the synthetic input reference, not the contents of a real external artifact. Each published file is max 16 KiB decoded (a persisted-content bound, not a general HTTP body limit). One file per Workspace revision and one write grant per attempt make the initial semantics deliberately small. There is no arbitrary file path, external object store, Git repo write, shared mutable filesystem or production security claim.

## Flow

```mermaid
flowchart TD
  W[(Workspace head v1 / immutable seed)]
  W --> S1[Session A / binding v1]
  W --> S2[Session B / binding v1]
  O[Workspace owner] --> G1[Grant A: attempt A / v1 / outputs/shared.txt]
  O --> G2[Grant B: attempt B / v1 / outputs/shared.txt]
  S1 --> L1[Separate physical scratch A]
  S2 --> L2[Separate physical scratch B]
  G1 --> L1
  G2 --> L2
  L1 --> P1[Durable stage A]
  L2 --> P2[Durable stage B]
  P1 --> CAS{PostgreSQL head CAS}
  P2 --> CAS
  CAS -->|first valid v1 expected| V2[(Immutable v2 and head v2)]
  CAS -->|other base v1 stale| NO[409 Conflict: no overwrite]
  V2 --> S3[New Session sees v2]
  S3 --> V3[New grant: can publish v3]
```

- `cp_workspace_write_grant`: one per attempt, exact workspace/session/task/attempt/epoch/base revision/path. Caller must own the Workspace and Task, and the local read-only profile must still be eligible. Worker cannot issue its own grant. A grant is bounded by the current lease; it is never inherited by a replacement attempt or implicitly expanded via a shared Workspace.
- `cp_workspace_stage`: one immutable staged blob per grant. Exact byte/hash retry under a live attempt returns the existing stage; different bytes conflict. Stage can be computed on an obsolete pinned base; no shared head changes. Staged bytes cannot be read through snapshot endpoints. Waiting or completed Tasks and remote A2A-only profiles cannot use this publication path.
- `cp_workspace_artifact`: append-only by application contract, unique (workspaceId, path, revision) and (workspaceId, revision), unique grant for a promoted version. Initial revision 1 seeded idempotently on acquire and upgrade. Older file versions are resolved by most recent artifact revision <= requested snapshot revision. File versions have immutable artifact IDs, distinct from Task results. Snapshot bytes checked against their recorded digest, returned no-store. Scope for owner is tenant/principal; Workers can only read their live bound Workspace revision.
- `WorkspaceFileLayer`: actual temporary local directories for snapshot copies and private staging. Verifies pinned scope and content digest; materializes bounded bytes, writes an output into its private layer, reads back the bytes to stage. No shared writable path; control-plane service never maps arbitrary path input onto its host filesystem. This is a worker-side file bridge, **not an OS security sandbox**, and is not yet wired into arbitrary native AgentScope/DSH file tools.
- Promotion transaction locks Worker slot, attempt, Task, then Workspace row. Revalidate capability and grant ownership, compare request digest to staged bytes, verify current lease after waiting for Workspace lock, check `head == grant.baseRevision == expectedRevision`; increment head and insert artifact in the same PostgreSQL transaction. The unique grant receipt supports exact retry while the lease is live, even after head advances; it does not write again. Other writer still on old revision gets conflict rather than silently rebasing. Promotion neither commits the Task nor sends Inbox output.
- Entire Workspace revision CAS is intentionally conservative: two different output paths still conflict if based on the same old head. Future versions may support per-path comparison, explicit merge/rebase and atomic multi-file commits; never bypass the owner grant or automatically overwrite. Closed/expired lease rejects further promotion including replay (owner can still read the published revision). Stage/grant/history are retained for fixture evidence; no GC or revoke API yet.

## Interfaces

[OpenAPI 0.13.0](../api/m13.openapi.yaml) — 48 paths, 74 schemas, local references checked.

| Method | Endpoint | Scope |
|---|---|---|
| POST | /v1/workspaces/{workspaceId}/write-grants | owner; grant single local attempt and output path |
| GET | /v1/workspaces/{workspaceId}/files?path=…&revision=… | owner; specified revision or current head |
| GET | /v1/worker-gateway/registrations/{registrationId}/leases/{attemptId}/workspace/files?leaseEpoch=…&path=… | worker; pinned revision only |
| POST | …/workspace/stage | matching live attempt and grant, bounded bytes + SHA-256 |
| POST | …/workspace/promote | matching live attempt/grant, exact base revision + staged digest |

## Acceptance

| Test | Observable assertion |
|---|---|
| Shared snapshot, separate Sessions | Two actual Worker types (direct and Java subprocess profiles) own different Sessions bound to same caller-owned Workspace v1; both materialize identical seed bytes into distinct private local directories |
| Explicit rights and private writes | Other caller cannot read or grant, Worker cannot self-grant, seed/traversal denied, grant A cannot be used by B, stage is private; actual same-path scratch files contain different candidate bytes |
| Simultaneous write conflict | Concurrent HTTP promotions at base v1 yield exactly one HTTP 200 and one 409; one v2 artifact, head advances once, staged loser preserved; repeat winner receipt returns same ID, changing loser expected revision cannot override grant |
| Snapshot stability and newer Session | Both old Sessions still see v1, no staged/published v2 path leaks into v1. New Session sees winner v2, new explicit grant publishes v3, v2 still readable by owner, seed unchanged. Normal Task completion and its own Inbox stay separate |
| Fenced recovery | Expired attempt's staged bytes cannot be promoted, even with old registration still live; reclaimed epoch retains logical Session/Workspace but cannot use previous grant, must receive a new one; replacement alone publishes |
| Restart | Stage persisted before closing CP; new CP app on same PostgreSQL promotes; another CP restart replays same promotion receipt, head and immutable bytes unchanged. No Task artifact/Inbox created by internal publication |
| M12 integration | Replace previous test-only Workspace revision bump with a real authorized M13 promotion by another local execution. Existing AgentScope checkpoint cannot be imported after revision changes; same runtime safely rebuilds and old checkpoint publication/load is denied |

Scope: same owner, two separate managed execution contexts. Tests deliberately reject other caller principals; they do **not** demonstrate cross-owner Agent-to-Agent authorization, network shared file mounting, arbitrary agent-generated file access, or actual business writes. Real subprocess test completion runs the existing M9 tool executor, while file staging uses the new Worker-side helper. No model calls.

**Verified 2026-12-29 16:35 Beijing time:** full **67 Java tests, zero failures/errors/skips (BUILD SUCCESS)** and **4 Node tests, all passed**. Concurrent test logged one accepted v2 promotion and one conflicting promotion, new Session publishing v3 with v2 preserved. CP restart test verified stage, promotion and exact receipt recovery; M12 real native checkpoint regression passed with actual M13 resource publication replacing the SQL-only revision change.

## Reproduce

```sh
cd dsh-worker
npm ci --ignore-scripts --no-audit --no-fund
npm test
cd ..
mvn -Pembabel,agentscope,dsh -Dpoc.dsh.node="$(command -v node)" test
```

Isolated Linux x86_64; Java 25.0.5.1, Maven 3.9.12, Spring Boot 4.2.0, PostgreSQL 14.25, Node 24.24.0. The same M12 optional native Harness tests execute without a paid model.

## Next decision

M14: explicit cross-Agent Workspace delegation, capability/identity-scoped read and narrow write grants, revocation at execution and resource-version checks. Do not equate membership in the organization or shared Task context with Workspace access. Later retention/GC must honor all versions referenced by Sessions, checkpoints, grants and published evidence.
