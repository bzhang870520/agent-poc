# M14 — Cross-Agent Workspace delegation, scoped claims and revocation

Extends [M13](implementation-m13.md). Two distinct Agent principals now collaborate on the same owner-controlled Workspace without merging their identities, Tasks, Sessions, or business permissions. The fixture models `agent-01` (owner) and `agent-02` (delegate) in tenant-01 as stand-ins for employee and organization Agents. No real employee directory, Agent identity federation, cross-tenant sharing or production security boundary is asserted.

## Contract

| Layer | Identity and authority |
|---|---|
| Workspace | Existing owner and seed; grants do not transfer ownership |
| WorkspaceDelegation | Explicit single-hop owner to another fixture Agent; one exact read path at pinned snapshot revision, optional one exact output path, database clock expiry, revoke timestamp, idempotent grant key |
| Delegated Task | Caller remains delegate, not owner; explicit immutable association to one resource delegation, admitted atomically with its Task; existing Task artifact and Inbox ownership remains with caller |
| Session / WorkerBinding | Separate execution Session / worker registration / attempt epoch, original owner's Workspace ID and fixed delegation revision, optional workspaceDelegationId |
| Workspace write grant | M13 derived one-attempt/path grant; can be requested by Task caller only if optional delegated write path is present and current head matches exact pinned base |
| Stage / promotion | Existing private stages and atomic head CAS, plus live resource delegation checked on every use and again after waiting for Workspace lock |
| Business effect | Unchanged; resource access does not imply approval, CRM write, remote A2A control or access to unrelated tasks/files |

The fixture supports one-hop delegation only between the two permitted Agent principals, not transitive re-delegation. The owner can authorize one **existing exact file** (seed or an earlier published output) at revision 1..head. A write scope is optional and restricted to `outputs/<safe-name>.txt` at the current head when issued. The subject cannot request arbitrary paths, alter revision or expand scope. TTL is 1..600 seconds. A new authority requires a new explicit owner-issued key; exact retry of an existing key returns the same descriptor (including revoked/expired status), never renews or resurrects it. Grant ID is not a bearer credential.

```mermaid
flowchart TD
  O[Owner Agent / Workspace and file versions] --> D[Delegation: Agent B, exact read path, revision, optional write path, TTL]
  D --> A[Agent B admits its own managed Task]
  A --> S[Distinct Session / WorkerBinding pinned to original Workspace and delegation]
  S --> R[Read only authorized path and revision]
  S --> G[Derived one-attempt write grant for permitted path]
  G --> ST[Private staged bytes]
  ST --> P{Live lease + live delegation + Workspace CAS}
  P -->|authorized| V[New immutable owner Workspace file version]
  O --> X[Owner revoke: exclusive delegation row lock]
  X -->|revoked first| DENY[403 on new read / stage / promotion / heartbeat / completion / reclaim]
  P -->|promotion first| V
```

## Enforcement and consistency

- `cp_workspace_delegation` immutable resource scope plus expiry and idempotent revoke timestamp. `cp_workspace_task_delegation` one immutable association per Task. Existing owner-only Workspace access remains unchanged. Grant issuance serialized by owner Workspace row; revocation locks only delegation row (no inverse Workspace/attempt locks).
- Delegated task admission is **explicit and atomic** with TaskService admission. Only the existing local M1 validation capability/version and matching immutable seed are accepted. Ordinary native Task or forwarded A2A message does not automatically pick up a grant. Replay with a different Task authority is rejected; no post-admission reassignment to a shared Workspace. Grantee owns the new Task; Workspace owner cannot read grantee Task merely because it owns the resource.
- Managed acquisition skips expired/revoked delegated queued tasks and rechecks the delegation in its transaction after selecting an attempt. Legacy unmanaged acquisition cannot claim delegated Tasks even when compatibility mode is enabled. Binding points to the original owner Workspace and revision; no fallback to grantee private Workspace, increasing version, or silently accepting a revoked grant. Reclaim uses the same delegation if still active, not the old attempt's write grant. New attempt requires a fresh derived write grant.
- Refetching published Workspace file bytes, obtaining a derived write grant, staging, promoting, heartbeat, new completion and reclaim check current authorization independently of registration/lease. Active grant row is locked SHARE on access; revoke takes UPDATE on the same row. Promotion checks again after obtaining head lock using database time; grant expiry is not extended by lease heartbeat. Atomic order: if promotion commits before revocation, that published version remains; if revocation commits first, the write cannot commit. No post-revoke replay of write grant/stage/promotion under the old authority. A previously committed Task completion receipt (IDs/revision only) may still be replayed, with no new result.
- Read path limited even for worker that has a valid binding, even when another file existed at the same revision. Publication of a newer version does not let the delegate read that version or the write path unless it is independently authorized. The owner can read new published bytes via its own resource authority; the delegate's Task result stays its own. No automatic onward delegation.
- Already delivered bytes and completed publications cannot be recalled by revocation. Worker scratch/sandbox cleanup and process termination are separate concerns; active local process is not forcibly terminated by this proof. Revoked accepted tasks remain ACCEPTED but are skipped; revoked running tasks cannot publish new results, renew execution heartbeat or recover, but may release their lease. Explicit terminal cancellation, task disposition and resource retention are later work. No real secret data or external business effects are used.

## HTTP interfaces

[OpenAPI 0.14.0](../api/m14.openapi.yaml), 52 paths / 78 schemas; local refs checked.

| Method | Endpoint | Role |
|---|---|---|
| POST | /v1/workspaces/{workspaceId}/delegations | owner, explicit delegate + path/revision/TTL |
| POST | /v1/workspaces/{workspaceId}/delegations/{delegationId}:revoke | owner, immutable revoke timestamp |
| GET | /v1/workspaces/{workspaceId}/delegations/{delegationId}/files?path=… | delegate with live grant, fixed snapshot |
| POST | /v1/workspaces/{workspaceId}/delegated-tasks | delegate, managed M1 Task + same grant |
| Existing M13 worker/owner write-grant, stage, promote endpoints | task caller / current Worker | derived authority checked, exact output path and original pinned base |

## Executable acceptance

| Test | Evidence |
|---|---|
| Cross identity, path and revision | agent-01 owns Workspace v2 with private file; agent-02 gets only its seed at v2, a separate own Task/Session; owner cannot read delegate Task, delegate cannot read ungranted file or gain ownership or issue onward grant. Actual Worker local file bridge stages permitted output and publishes v3 visible to owner. Existing M1 Task separately completes; same grant key does not renew |
| Revocation between stage and promotion | Stage persisted, owner revokes; direct and worker reads, write-grant, stage, promotion, heartbeat, new completion, claim retry and reclaim denied; no new artifact or Inbox. Repeating revoke/issue returns same revoked grant |
| Read-only / expiry / isolation | Read-only delegation cannot get output grant. Deterministic database-clock expiry of queued task means no further delegated read/admission; scheduler claims unrelated native Task under delegate's own distinct Workspace |
| Concurrent revoke and promote | Concurrent HTTP calls lock same row; revoke committed, promotion either wins before revoke or gets 403; afterward replay or new publication denied. Positive case also verifies already committed file still owner-visible and previous completed Task receipt replay is read-only |
| Restart and legacy barrier | CP restarts with same PostgreSQL; legacy compatibility acquisition cannot claim queued delegated Task, managed worker does; stage then revoke; after another CP restart reads and promotion remain denied, head unchanged |
| Prior milestones | Actual AgentScope completed-turn restore, DSH cross-format rebuild, M13 CAS/stage/restart and M3/M7 effect handling retained |

**Verified 2026-12-29 16:43 Beijing time:** all **72 Java tests** (zero failures/errors/skips, BUILD SUCCESS) and **4 Node tests** passed. The actual concurrent attempt logged promotion status 403 after revocation committed. The successful-publication case separately verified durable owner visibility after revocation and exact prior completion receipt replay. The restart regression exercised managed-only acquisition even with legacy compatibility enabled, then durable stage and revocation across application restarts.

## Reproduce

```sh
cd dsh-worker
npm ci --ignore-scripts --no-audit --no-fund
npm test
cd ..
mvn -Pembabel,agentscope,dsh -Dpoc.dsh.node="$(command -v node)" test
```

Isolated Linux x86_64, JDK 25.0.5.1 / Maven 3.9.12 / Spring Boot 4.2.0 / PostgreSQL 14.25 / Node 24.24.0. Synthetic fixture identity, no paid model API call. Actual file reads/writes come from M13 private worker file bridge, not arbitrary native Harness tools. This slice proves explicit resource authority enforcement and consistency, not a general Agent IAM service, external policy federation, arbitrary delegation chains, or a production distributed sandbox.

## Next decision

M15 should define the disposition of tasks whose grant is revoked/expired or whose lease is unrecoverable: explicit blocked/cancelled/failed semantics, authorized cancellation, stale completion rejection, durable events, resource lease release, and safe result visibility. Keep external A2A unknown effects and M3 governed writes under their own reconcile boundaries; cancellation cannot claim an external effect was undone.
