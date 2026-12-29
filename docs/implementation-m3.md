# M3 — Authorization, Approval, Fencing & Reconciliation (model-free)

## 范围

基于 M2，单个非业务特定的合成 Action：对 `fixture-record` 作版本保护 UPDATE。与普通 Task 和 Graph 同用 Control Task / Attempt / Dispatch / Artifact / Inbox 事实表。固定图与 A2A 最小协议仍保持原样；本切片未将治理扩展到所有图节点和 A2A/MCP/业务系统，不接 LLM。

```mermaid
sequenceDiagram
    participant H as Employee source
    participant A as Employee Agent
    participant B as Organization Agent
    participant C as Control Plane / PDP
    participant P as Human Approver
    participant W as Worker
    participant T as Synthetic target
    H->>C: d1 to A
    A->>C: d2 to B (narrow)
    B->>C: Action + expectedVersion + payload
    C-->>B: WAITING_APPROVAL
    P->>C: decision + exact payloadHash
    C-->>W: explicit governed-v1 lease
    W->>C: Apply(attempt, leaseEpoch)
    C->>C: recheck delegation, approval, permissionEpoch
    C->>T: guarded target transaction
    T->>T: CAS version + unique Action receipt
    Note over C,T: Target commit may precede CP acknowledgment
    C-->>B: COMPLETED or RECONCILING
    B->>C: reconcile (never blindly resend)
    C->>T: inspect authoritative fixture ledger
```

## 权限与审批

- 合成 identity tokens 独立，新增可选环境变量 `POC_EMPLOYEE_TOKEN`、`POC_APPROVER_TOKEN`、`POC_WORKER_B_TOKEN`，必须各不相同；缺失时该身份不可用。不是生产 IAM，不提供默认凭证。
- 来源为固定 employee-01 的 fixture authority。允许 `employee-01 → agent-01 → agent-02`，最大两级；父子连续、同 tenant、同 target/action、子有效期不晚于父级、禁止环及未获再委派。资源和动作采用单一精确范围（不实现通配符/任意集合/完整 IAM 权限交集）。
- Action 明确 ON_BEHALF_OF，实际 actor 与 representedSubject 分开，AS_SELF 不作为后备授权。撤销父级使子链新操作拒绝，权限代际与租约代际分开。
- Task admission 原子写入 Task / Action / ApprovalRequest；未批准前无 dispatch。指定独立 human approver 查询真实 payload / expectedVersion / actor / hash，提交精确 payloadHash 的 APPROVED 或 DENIED；错人、错 hash、过期、改变既定决策拒绝。Approval 绑定 policyVersion、permissionEpoch、批准时刻、有效期与已核验 Action 内容，不因换 Worker 而改变。
- `authorize` 逻辑为最小 PDP，`apply` 与 guarded target 为 PEP。真正目标写入前重查整条委派链、当前 epoch、批准 hash、版本和时效、Worker lease。已失权且未派发可安全 FAILED；有未知目标效果不能直接宣布未写入。当前是保守的 tenant-wide epoch，任意撤销可能使同 tenant 其他审批失效，后续应细化权限版本依赖。记录发起、决策、撤销、拒绝派发、重绑、结果事实等审计；未实现所有拒绝/读取的完备审计。

## 执行与恢复

- Worker profile `governed-v1` 与默认 m1、graph-v1 区分。原 M1/M2 events endpoint 不接受 governed Action 的通用“完成”回执；Worker 不能借模型输出伪造业务结果。
- 仅在未派发、旧租约过期且授权仍有效时显式 rebind；保持 Task/Action/Approval ID，旧 Attempt 置 EXPIRED、新 Attempt 由 acquire 取得递增 leaseEpoch。数据库 partial unique index 保证每个 Task 最多一个 RUNNING Attempt。
- 目标在另一个独立数据库事务中执行 `UPDATE fixture_target ... WHERE target_ref=? AND version=?`，同时插入按 Action ID 唯一的 `fixture_target_receipt`。获批 R1 后 R2 改变时绝不写入。独立提交之后控制面的确认可丢失。
- `simulateLostReceipt` 模拟目标成功后控制面不知道结果；`simulateLostBeforeTarget` 模拟派发记录后、目标事务前的未知。两者仅为 fixture 故障注入，不是网络故障实测。Task 进入 RECONCILING，不能直接重绑或重发。
- 对账：发现并验证目标账本的 action/payloadHash/前后版本/attempt 证据则仅确认控制面事实，生成一次 Artifact/Inbox。即使原授权已撤销，历史效果的确认仍不是新写入。无账本时，**本 fixture** 因目标和 CP 同库，通过同一锁与 dispatch 状态 fence 证明旧派发不会再生效，当前授权有效才能重排；否则拒绝并关闭。真实远端不能以本地无记录作为未发生证据。
- 目标事务、CP 派发事务、CP 确认事务彼此独立提交，但仍位于同一独立 PostgreSQL。tenant epoch lock + Task lock 串行化撤销、目标写入和确认。这是可验证的单库协调模型，**不是跨服务分布式原子性、生产级 exactly-once、通用外部系统接入或真实身份隔离认证**。生产外部目标需自身条件写及幂等凭证、可信授权桥和可查询目标事实；不可盲重试。

## API 与数据库

[OpenAPI M3](../api/m3.openapi.yaml)；[M2 原 API](../api/m2.openapi.yaml)。

新增 `cp_permission_epoch`、`cp_delegation`、`cp_governed_action`、`cp_approval`、`cp_governance_audit`、`fixture_target`、`fixture_target_receipt`；扩展 Task/Attempt 状态、每任务历史 attempt generation。启动 SQL 仅用于隔离 PoC，未做生产版本化迁移、并发启动或数据迁移压测。

## 实测结果

2026-12-29 13:29 CST；Java 25.0.5.1 / Spring Boot 4.2.0 / Maven 3.9.12 / 独立真实 PostgreSQL 14.25。执行 `mvn -B test`（本次使用离线缓存）。**17 tests, 0 failures, 0 errors, 0 skipped — BUILD SUCCESS**。

| 新增 M3 验收 | 验证结果 |
|---|---|
| 委派与审批隔离 | 不可扩大有效期/资源、禁止循环或 AS_SELF 后备；他人不能读取 Task；未经授权或错误 hash 不能批；拒绝不创建 dispatch |
| R1/R2 | 批准后改变 target version，目标条件写返回冲突，实际目标保留外部 R2、零新回执 |
| 撤销 | 活跃 Worker/已批准情况下撤销父级，permissionEpoch 递增，目标版本不变、拒绝审计提交 |
| 过期审批 | 活跃租约也不能执行过期审批；已知未派发安全 FAILED |
| 重绑定 | Worker A 过期；同 Task/Action/Approval 由 B 取得新租约代际；旧 Worker 与通用 events 旁路拒绝 |
| 未知已写 | 模拟目标已提交，Task RECONCILING；禁止直接重发/重绑；撤销后仍能对账历史效果，目标只写一次、Inbox 一次 |
| 未知未写 | 目标账本空且同库 fence 证明无效果；保留 Action 重新排队，旧 lease 失效、新 Worker 写一次 |
| 并发重复执行 | 两个同时 Apply 请求，一个 200、一个 409，目标账本与 Inbox 各一条 |
| 重启 | Spring ApplicationContext 与 HTTP server 重启，保留 PG；未知已写状态恢复并对账，不重复写目标 |
| M1/M2 回归 | 原 8 个 HTTP/PG/图/A2A/重启测试通过 |

下一阶段建议验证对外治理接口与 PEP 的可插拔边界，并接入 Intelligence Plane 的 PlannerPort：先以合成 Goal/Action 运行 GOAP 规划，再按需接 Embabel 与真实 LLM 做实测。尚未实现任意 DAG patch、A2A Send 前耐久交互意图与第三方 SDK conformance、完整审批重新发起/取消、跨租户 IAM、真实 Worker Session 迁移，不能将其标为已完成。
