# 05｜WorkerBinding & Event 评审草案

状态：核心原则已确认（2026-12-29），接口候选与验收待细化。前置模块已确认核心方向：[Identity & Assignment](identity-assignment-v0.1.md)、[Capability & Registry](capability-registry-v0.1.md)、[Delegation & Policy](delegation-policy-v0.1.md)、[Task & Approval](task-approval-v0.1.md)、[TaskGraph 与 A2A 兼容](task-graph-a2a-v0.1.md)。

## ADR-05：调度资源与 Agent 身份分离；控制面有事实，执行面有运行状态

```mermaid
flowchart TD
  GRAPH[TaskGraph / ready TaskNode] --> T[Control Task]
  T --> R[Capability Resolver / Policy]
  R --> S[Runtime Scheduler]
  S --> B[WorkerBinding / Attempt / Lease]
  B --> WG[Worker Gateway]
  subgraph EXEC[Execution Plane]
    GW[General Agent Worker]
    CW[Coding Agent Worker]
    TW[Tool Executor Worker]
    WF[Workflow Worker]
    SS[Session / Checkpoint]
    WS[Workspace / Artifact Service]
    SB[Sandbox / Isolation]
  end
  WG --> GW
  WG --> CW
  WG --> TW
  WG --> WF
  GW --> SS
  CW --> SS
  GW --> WS
  CW --> WS
  TW --> WS
  GW --> SB
  CW --> SB
  TW --> SB
  WG --> E[Validated Event Intake]
  E --> LOG[Durable Task Event Log]
  LOG --> T
  LOG --> MG[Message Gateway / Inbox]
```

Organization Agent 在智能层决定业务目标/计划，TaskGraph 控制层确认就绪条件，Capability Resolver 给出已校验的提供者与入口约束，Runtime Scheduler 选择 Worker 类型及具体资源。Scheduler 不调用 LLM 识别业务意图。跨 Agent 通信经 Agent Message Gateway；Worker Gateway 仅管理执行连接、租约、运行命令与回执。

## 1. 核心对象

| 对象 | 关键字段（候选） | 语义 |
|---|---|---|
| RuntimeProfile | profileId + version, workerType, harnessType/versionConstraint, requiredCapabilities, isolationRequirements, resourceConstraints, checkpointCompatibility | 运行要求，可由 Agent Definition/Binding 引用 |
| WorkerRegistration | workerId, authenticatedWorkerPrincipalId, workerType, supportedHarnesses/versions, region/resourceTags, availableCapacity, connectionEpoch, status | 资源事实，不授予业务权限 |
| WorkerBinding | bindingId, revision, controlTaskId, graphId/nodeId（可选）, agentId, definitionVersion, capabilityVersion, resolutionEvidenceId, runtimeProfileRef, workerId, harnessType/version, sessionRef, workspaceRef | 一次执行关联，可追溯版本，不以 endpoint 表达身份 |
| ExecutionAttempt | attemptId, controlTaskId, attemptNo, bindingId, leaseEpoch, status, checkpointRef, outcomeRef | 一次运行尝试，与逻辑业务动作分离 |
| WorkerLease | leaseId, workerId, attemptId, bindingId, leaseEpoch, issuedAt, expiresAt, state | 限定当前有效执行宿主；不是授权令牌 |
| WorkspaceBinding | workspaceRef, task/session/agentRef, accessScope, immutableArtifactRefs, writePolicy | Workspace 可共享关联，访问按真实主体/范围校验 |
| RuntimeEvent | eventId, tenantId, taskId, attemptId, workerId, leaseEpoch, producerSequence, type, payloadRef/hash, observedAt, contractVersion | Worker 发出的状态或产物证据 |
| TaskEvent | eventId, taskId, taskRevision, eventType, causationId, correlationId, actorPrincipalId, acceptedAt, payloadRef/hash | 控制面经验证、持久化的事实事件 |

Worker 是运行资源；AgentIdentity 是业务主体；Session 是 Harness 上下文；Workspace 是逻辑文件资源；Sandbox 是执行隔离。四者不应混成一个对象，一个 Worker 可承载多 Instance/Session，受资源、租约和隔离策略限制。Workspace 可由多个 Session 经分别授权绑定；销毁 Sandbox 或释放 Worker 不代表删除 Workspace/Artifact。

## 2. 调度、绑定、租约

### 调度条件

- Task/Node 就绪，输入和目标契约明确；Capability Binding 与版本经过 Resolver/Policy 判定。
- RuntimeProfile 约束 WorkerType、Harness/版本兼容、隔离要求、目标区域/网络、资源预算及可选 Session/Checkpoint 格式。运行要求与实际可用资源分开。
- 候选 Worker 需身份可信、存活、能力/资源满足、具有相应隔离；不根据 Worker 心跳自动授权业务动作。
- 当前候选不足则 Task 留在待调度状态，给出明确原因。不要因资源不足放弃隔离、权限或版本限制。
- 如重绑定，必须明确 Attempt 代际及原动作是否需要对账；不能自动切换 Capability 版本或 Agent Identity。

### 租约与 fencing

```mermaid
sequenceDiagram
  participant S as Scheduler
  participant A as Worker A
  participant B as Worker B
  participant C as Event Reducer
  S->>A: attempt-1 / leaseEpoch 7
  A->>C: event / seq1 / epoch7
  C-->>A: accepted
  Note over S,A: heartbeat lost; lease expires
  S->>B: explicit rebind / attempt-2 / epoch8
  A->>C: late completion / epoch7
  C-->>A: reject stale transition
  B->>C: current event / epoch8
  C-->>B: accepted if valid
```

LeaseEpoch 防止过期执行宿主更新控制面的当前 Attempt/Task；PermissionEpoch 表示当前授权版本，两者不能混用。Lease 有效不证明当前业务权限仍有效；权限仍获准也不允许过期 Worker 推进任务。新的租约不意味着旧 Worker 已在外部系统停止；目标端效果只由目标端原子条件、幂等或受控执行/对账保障。

### Session 与恢复

WorkerBinding 可携带 Session/Checkpoint 引用，但具体 Harness 是否支持恢复、兼容哪些版本、是否可跨宿主迁移由 RuntimeProfile 和适配器声明。选中支持同一 checkpoint 格式并能安全恢复的资源才可选择恢复路径；不兼容时重新建立上下文并按任务/动作证据重建必要输入，不伪装成透明迁移。不能因新 Worker 读不到旧 Session 重做已确认业务动作。

## 3. Worker Gateway 南向协议（候选）

Worker 发起受认证主动连接（WSS/长轮询/受控连接均可），不要求员工设备暴露公网入站端口。传输适配器与下列业务命令语义分离。

| 契约 | 方向 / 语义 |
|---|---|
| RegisterWorker | Worker → Gateway：声明类型、版本、容量和隔离能力；服务端验证身份 |
| AcquireLease | Worker → Gateway：获取限定于当前 Attempt、绑定和代际的短期 Lease |
| StartExecution | Gateway → Worker：携带 taskId, attemptId, bindingId, leaseEpoch, profile/version, inputRef/authorizationRef |
| Heartbeat / RenewLease | Worker → Gateway：验证租约状态及当前代际；续租不是重新授予业务权限 |
| EmitEvent | Worker → Gateway：发送运行事件和产物/回执引用；接收 ACK/拒绝 |
| CancelExecution | Gateway → Worker：受授权的显式取消；确认实际停止状态 |
| ReconcileExecution | Gateway ↔ Worker/目标端适配器：独立核实运行状态及未知外部效果 |
| ReleaseLease | Worker → Gateway：释放资源，保留 Task、Session/Artifact 的相应持久事实 |

可沿用总览 `/v1/workers:register`、`/v1/worker-leases:acquire`、`/v1/executions/{id}:heartbeat`、`/v1/executions/{id}/events`、`/v1/executions/{id}:reconcile` 和 `/v1/executions/{id}:release`；Start/Cancel 是控制面经现有连接发送的命令，不需要具体设备监听公网 HTTP。

## 4. Runtime Event 与 Task Event 分层

```mermaid
flowchart LR
  W[Worker Runtime Event] --> V[Verified Intake: actor + lease + attempt]
  V --> D[Dedup / sequence check]
  D --> R[Task Reducer / state validation]
  R --> L[Atomic state + durable event]
  L --> P[Task projection]
  L --> O[Observation stream]
  L --> I[Inbox / notification outbox]
  V -->|stale / rejected| A[Audit only]
```

Worker 的事件是对运行时状态的声明；验证通过且满足状态转换、事件去重和当前代际要求后才成为 Control Plane 事实。Worker 不直接写 Task 版本。对已过期 Lease 的拒绝事件保留审计必要元数据，不向未经授权的用户暴露内容，也不推动当前状态。

建议最小事件分类：

- Control：TaskAccepted、GraphPatched、CapabilityResolved、PolicyChecked、ApprovalRequested/Decided、WorkerBound、LeaseExpired、AttemptCreated/Started、CancelRequested、TaskTerminal。
- Execution：Progress、CheckpointAvailable、ActionDispatched、ArtifactProduced、AttemptPaused/Failed/Finished。
- Effect / Reconciliation：ActionConfirmed、ActionOutcomeUnknown、ActionReconciled（由经授权的证据通道校验产生）。
- Delivery：ResultQueued、Delivered、Acknowledged、DeliveryRetried；不改变 Task 的业务完成定义。

示例 Worker 事件（身份与代际由认证及租约验证）：

```json
{
  "eventId": "runtime-event-01",
  "controlTaskId": "task-02",
  "attemptId": "attempt-02",
  "workerId": "worker-02",
  "leaseEpoch": 8,
  "producerSequence": 1,
  "eventType": "ArtifactProduced",
  "payloadRef": "artifact://result-02@v1",
  "contractVersion": "1"
}
```

EventId 去重范围明确；每个 Attempt 的 producerSequence 与 Task 的单调 taskRevision 独立。乱序或缺口需明确缓冲、补传、对账或拒绝策略，禁止依靠各机器 wall-clock 排序。状态归约与持久事件、待发送通知应在对应一致性边界原子提交；重复 outbox 投递独立去重。快照与日志版本对应，内部从 revision 严格向后追赶，无 snapshot-to-tail 或 replay-to-live 间隙。

## 5. 迟到 Worker 与真实效果对账（关键验收）

场景：A 在 leaseEpoch=7 时派发已批准的 Action D（针对 artifact@v1）；目标系统实际写入一次，但响应丢失。租约到期，B 获得 epoch=8；A 的迟到 success 事件随后到达。

1. 控制面拒绝 A 迟到事件作为当前 Attempt/Task 状态转换，仅记录审计；不得复活 A。
2. B 不能立即重新派发 D。通过独立、已授权的目标端查询，按稳定 actionId、目标及精确输入版本核实真实业务回执。
3. 若确认原效果，独立 reconciliation 通道记录一次效果并按当前规则解决未知状态；目标写入计数仍为一，旧 Attempt 不恢复。
4. 若查询仅返回含糊的 not-found（例如最终一致的读取），保留 RECONCILING，不新增写入。
5. 仅在目标端证明尚未执行且排除旧请求稍后提交，或目标端支持同一仍有效幂等键的安全重放时，才允许当前 Attempt 在重新检查当前权限及审批后重试。

该测试要断言目标写入日志，而非只检查 Worker 报告或 A2A Task 状态。Lease fence 只保证控制面归约的代际，不天然保证外部业务副作用 exactly-once。

## 6. 验收（待执行）

| 场景 | 可观察结果 |
|---|---|
| Graph T2/T3 同时就绪且异构 RuntimeProfile | 分别产生合法 WorkerBinding/Attempt，身份保持，独立回传结果，T4 等待 Join |
| 同类型 Worker 容量不足或隔离不满足 | 明确待调度，无 LLM 重新判断、无权限降级 |
| Worker A 心跳失效，B 新租约 | A 的旧状态回执不能更新 B 的 Attempt |
| A 已写目标但回执丢失、B 对账 | 真实效果一次、独立查证解决未知状态；暧昧负向查询不重试 |
| Worker 重连重复提交 eventId 或乱序/缺口 | 不重复归约；明确缺口恢复/拒绝；Task revision 单调 |
| 外部 A2A 未提供 provider 去重能力且首次响应丢失 | 不盲发第二条 Send；进入未知结果或人工对账 |
| Harness checkpoint 格式不兼容 | 明确拒绝透明 resume 或选择受控重建；不重复已确认外部效果 |
| Session/Worker 释放但共享 Workspace 仍被引用 | Workspace 和正式 Artifact 按独立策略保留，不级联删除 |
| 状态已提交但客户端观察/离线通知断开 | GetTask 或订阅恢复当前状态；逻辑 Inbox 另外验收；不新增 Task/Attempt |

## 已确认的三个原则（2026-12-29）

1. WorkerBinding 连接 TaskNode/Control Task 与具体 Runtime Worker；WorkerType/Harness/资源选择由确定性调度完成，身份与业务授权不由 Worker 决定。
2. WorkerLease/leaseEpoch 管理执行代际；PermissionEpoch 管理权限代际，两者独立。旧 Worker 不可推进 Task，但外部真实效果可由独立目标端证据对账。
3. RuntimeEvent 与 Control TaskEvent 分离，通过经验证的事件归约和可恢复的持久化日志推进状态；事件流、Inbox、业务效果独立验收。

完成本轮后：检查五个模块与 TaskGraph 的接口一致性，确定最小纵向 PoC 验收，随后再选择技术栈和实现顺序。所有测试仍未运行，无生产部署。

参考：[Temporal Activity 定义](https://docs.temporal.io/activity-definition)（对照观察与执行重试）、[A2A 1.0 规范](https://a2a-protocol.org/v1.0.0/specification/)（跨 Agent 交互及观察契约），不预设采用这些运行时实现。
