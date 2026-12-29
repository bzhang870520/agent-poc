# M16 — Durable lifecycle patrol and reference-aware staging GC

Extends [M15](implementation-m15.md). An expired execution lease is not necessarily a failed business Task. A stale Workspace stage is not necessarily garbage. The patrol identifies candidates and persists the latest observation; only a conservative terminal-stage collector actually removes bytes.

## Separate responsibilities

| Component | Authority |
|---|---|
| LifecycleSweepService | Internal bounded inspection of database clock, current lease/registration, grant and durable journal state; observes, does not choose a new Worker or execute a tool |
| LifecycleFinding | Per Task, observed Attempt/epoch and Task revision, classification, ACTIVE/RESOLVED, first observed/last checked/resolved timestamps. Not a lease, Task transition or external receipt |
| Worker Gateway / TaskLifecycle | Existing explicit reclaim and owner-authorized termination with their own current capability/authority/lease/revision checks |
| External reconciliation | M7 observes known remote task/result without another Send; ambiguous journal remains reconciliation-required. M3 reconciles dispatched/unknown write independently of Task lifecycle |
| Stage GC | Reclaims only unpromoted, unreferenced stage payloads of terminal Tasks after retention; preserves immutable grant/provenance and GC tombstone |

### Finding classification

| Observed condition | Classification / meaning |
|---|---|
| Local managed read-only attempt TTL elapsed or its registration became invalid | LOCAL_RECOVERY_CANDIDATE, consider explicit reclaim (not guaranteed; actual reclaim revalidates registry and permissions) |
| Expired remote attempt; prior journal KNOWN or COMPLETED and journal enabled | REMOTE_OBSERVE_CANDIDATE, use existing observe-only recovery |
| Expired remote attempt; missing, UNKNOWN or BLOCKED journal | REMOTE_RECONCILIATION_REQUIRED, never resend merely because lease expired |
| Governed Task reconciling/unknown or expired DISPATCHED attempt | GOVERNED_RECONCILIATION_REQUIRED, preserve independent target ledger. A live DISPATCHED interval alone is not reported as unknown |
| Other expired governed or legacy attempt | GOVERNED_RECOVERY_REVIEW / LEGACY_RECOVERY_REVIEW, only specialized handling |
| Queued/running delegated Task whose grant is revoked/expired | WORKSPACE_AUTHORITY_LOST, owner's explicit M15 disposition remains available; no automatic new execution |

The sweep reads current database time; it scans candidates and formerly ACTIVE findings in bounded batches (default 50, max 100). For each Task, lock attempts then Task and delegated grant (NOWAIT). Recheck live committed facts under these locks; if a transition is busy, skip and retry on a later sweep. Existing actions remain the authority: no lease timestamp, Task status, Task revision, business receipt, dispatch, grant, or Inbox is modified by observation. No automatic cancel, failure, rebind, or remote retry. When explicit owner disposition/reclaim/reconciliation or renewed liveness makes the condition no longer apply, mark the current finding RESOLVED (not equivalent to Task success). Repeated identical observations update checked time, without duplicate rows; change of condition replaces the latest actionable observation. This is a latest durable view, not yet a full historical telemetry/event-store.

Owner read endpoint `GET /v1/tasks/{taskId}/lifecycle-finding` exposes the relevant scoped observation, not a public global patrol list. Both Task tenant and caller identity must match. No public delete or sweep-trigger endpoint.

## Reference-aware stage collection

```mermaid
flowchart TD
  S[Private stage bytes / source grant] --> C{Source Task and attempt terminal?}
  C -->|no| KEEP[Retain]
  C -->|yes| T{Stage age and terminal-event grace elapsed?}
  T -->|no| KEEP
  T -->|yes| R{Published artifact reference or Session checkpoint or running attempt?}
  R -->|yes| KEEP
  R -->|no| L[Attempt and Task locks / recheck exact candidate / stage lock]
  L -->|busy or changed| KEEP
  L -->|eligible| X[(Atomically store GC tombstone + delete only stage payload)]
```

- `cp_workspace_stage.created_at`: old schema rows get migration-time timestamp, conservative fresh retention. Grace is measured from the *later* of stage creation and terminal Task event, not merely stage age. Server default 86400 seconds, minimum 60 seconds for fixture configuration. Database time is authoritative; no caller-supplied cutoff.
- Eligibility requires terminal Task (COMPLETED, CANCELED, FAILED), closed originating attempt, no RUNNING attempt for that Task, valid recorded SHA-256, and both grace conditions elapsed. Stage referenced by any published Workspace artifact is retained even though artifact has a copy of the bytes. Any native checkpoint for the same logical Session conservatively protects that stage, even though the current checkpoint contract treats bytes as opaque and has no explicit stage dependency list. Old attempt of a still-running/recoverable logical Task is retained.
- Worker stage/promotion/checkpoint publication already locks source attempt and Task. Collector obtains those same locks NOWAIT and re-evaluates eligibility; then locks exact stage row. The terminal Task prevents subsequent valid reference creation under the old lease. In one PostgreSQL transaction insert immutable `cp_workspace_stage_gc` tombstone (grant ID, SHA-256, byte length, original creation/terminal/reclaim timestamps), delete precisely the stage row, commit. Exact grant identity remains; the Workspace store rejects recreation or promotion of collected staging bytes. Two sweepers can race, but only one removes and records the row. No external network deletion or filesystem traversal; physical PostgreSQL disk reclamation via VACUUM is not measured.
- All Workspaces, logical Sessions, checkpoint bytes, published Workspace/Task artifacts, grants, completion receipts, dispatch journals, approvals and Inbox remain. Worker-local private temp directory cleanup is already handled in the fixture adapters; there is no distributed mount/OS scratch reaper or arbitrary production data deletion here.
- Current bounded query ordering prioritizes uninspected / older checked findings, and eligible old stages. Repeatedly locked candidates can delay later ones in a saturated batch; production needs indexed candidate queues, paging/fairness, metrics and shard/leader strategy. This fixture safely skips rather than waits on active execution locks.

## Automatic patrol (opt-in)

Default is disabled. Enabling the service-level scheduler runs a real Spring fixed-delay job; the same bounded service can be invoked internally by tests. Configuration:

```properties
poc.lifecycle.sweep.enabled=true
poc.lifecycle.sweep.interval-ms=5000
poc.lifecycle.sweep.batch-size=50
poc.lifecycle.stage-retention-seconds=86400
```

Corresponding optional environment variables: POC_LIFECYCLE_SWEEP_ENABLED, POC_LIFECYCLE_SWEEP_INTERVAL_MS, POC_LIFECYCLE_SWEEP_BATCH_SIZE, POC_WORKSPACE_STAGE_RETENTION_SECONDS. No automatic external action from the scheduler. Default disabled for earlier fixture integration tests, actual scheduled callback validated in a separately restarted test CP.

## Acceptance

| Case | Observable result |
|---|---|
| Expired registration/local recovery | Durable candidate for the exact old attempt/epoch/revision; Task and attempt unchanged, other caller denied, repeated patrol no duplicate. Explicit reclaim produces new lease; prior finding RESOLVED |
| M14 revoked/expired authority | Running and queued grant-loss findings; no automatic terminal disposition. Owner M15 disposition resolves observations |
| M7 known vs unknown | Existing actual loopback A2A journal tests classify known stale task as observe candidate and unknown as reconcile; original tests still prevent second Send |
| M3 unknown and in-flight | Actual target committed with lost acknowledgment remains reconciliation required; after independent ledger resolution finding RESOLVED. A modeled live DISPATCHED interval alone is not labeled unknown; expiry promotes review to reconciliation, no simulated write |
| GC grace and concurrency | Live aged stage retained; canceled stage still within terminal grace retained. Hold source attempt row -> busy skip; release -> two concurrent sweepers yield exactly one tombstone/delete. Published stage and old recovery stage retained; published file bytes readable |
| Native checkpoint retention | Actual AgentScope completed-turn checkpoint and private stage, graph root canceled, age both stage and terminal event; collector preserves checkpoint and stage |
| Actual scheduler/restart | Stage created/canceled and aged, stale local lease; first CP disabled -> no sweep. Restart with opt-in 100 ms scheduler -> tombstone and finding appear without manual sweep. Restart again -> both persist, no double collection; stale Task still RUNNING |

[OpenAPI 0.16.0](../api/m16.openapi.yaml): 57 paths / 82 schemas, local references checked. The only new public interface is owner finding read. Notice the distinction between a *finding* and a *decision*, and between retained private stage bytes, durable evidence, and external effects.

**Verified 2026-12-29 17:03 Beijing time:** full **85 Java tests, zero failures/errors/skips (BUILD SUCCESS)** and **4 Node tests passed**. The final recurrence verifies the modeled live DISPATCHED interval does not produce a false unknown-effect finding, whereas its expired lease produces reconciliation-required. Real opt-in scheduled restart test, concurrent terminal-stage collector, actual native checkpoint retention, remote known/unknown and prior M1–M15 regressions all passed.

## Reproduce

```sh
cd dsh-worker
npm ci --ignore-scripts --no-audit --no-fund
npm test
cd ..
mvn -Pembabel,agentscope,dsh -Dpoc.dsh.node="$(command -v node)" test
```

Isolated Linux x86_64, JDK 25.0.5.1, Maven 3.9.12, Spring Boot 4.2.0, PostgreSQL 14.25, Node 24.24.0. Synthetic fixtures, no paid model call or external business operation.

## Next decision

M17: unified control-plane trace, audit and operational visibility across TaskGraph, Agent Message/A2A, WorkerBinding, Session, Workspace version and resource grant. Include lifecycle findings and GC tombstones while keeping native model transcripts/private payload out of the general operational view. Verify end-to-end correlation, scope and denial/recovery audit evidence.
