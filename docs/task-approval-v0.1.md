# 04｜Task & Approval 评审草案

状态：核心原则与任务图方向已确认（2026-12-29）；接口候选与验收待细化。前置：[Identity & Assignment](identity-assignment-v0.1.md)、[Capability & Registry](capability-registry-v0.1.md)、[Delegation & Policy](delegation-policy-v0.1.md)。本模块定义持久任务、执行尝试、动作与审批的闭环，不预设业务工作流或 Harness 的内部 Session 数据结构。

## ADR-04：Task 是控制面持久化工作单元，不是 Session 或执行尝试

图结构增补：见 [TaskGraph 与 A2A 兼容设计](task-graph-a2a-v0.1.md)。TaskGraph、TaskNode、TaskEdge 明确建模，TaskRelation 保留委派或其他关联的表达；图中的可执行节点引用 Control Task。

```mermaid
erDiagram
  TASK ||--o{ EXECUTION_ATTEMPT : attempts
  TASK ||--o{ ACTION : requests
  TASK ||--o{ TASK_RELATION : relates
  ACTION ||--o{ APPROVAL_REQUEST : requires
  APPROVAL_REQUEST ||--o| APPROVAL_RECEIPT : decides
  ACTION ||--o{ ACTION_RECEIPT : reconciles
  EXECUTION_ATTEMPT }o--o| SESSION_REF : uses
  TASK ||--o{ DELIVERY : produces
  TASK ||--o{ TASK_EVENT : emits
```

| 对象 | 关键字段及含义 |
|---|---|
| Task | controlTaskId, tenantId, callerPrincipalId, intentRef, capabilityRef/version, inputRefs, authorizationContextRef, contractVersion, revision, status, outcomeRef |
| TaskRelation | parentTaskId, childTaskId, relationType, delegationRef, resultContractRef；任务依赖/派工关系，不意味着自动获得权限 |
| ExecutionAttempt | attemptId, taskId, attemptNo, bindingId, leaseEpoch, sessionRef, status；一次执行尝试，失败可重绑定 |
| Action | actionId, taskId, actionType, targetRef/version, input/payloadHash, approvalBasisRefs, state；一个可追溯的预期外部效果 |
| ApprovalRequest | approvalId, taskId, actionId, target/payloadHash, basisRefs, decisionOwnerRef, expiresAt, status；不能让执行者自行给自己批准 |
| ApprovalReceipt | approvalId, approverPrincipalId, decision, decidedAt, payloadHash, approvalBasisRefs, policyVersion；独立审计证据 |
| ActionReceipt | actionId, targetRef, attemptId, outcome, externalReceiptRef, observedAt；目标端事实与对账证据 |
| Delivery | deliveryId, taskId, recipientPrincipalId, messageId, status；逻辑结果投递独立于 Task 完成 |
| SessionRef | harnessType, sessionId, checkpointRef；上下文连续性属于 Runtime |

同一个 Task 可以跨多个 Attempt 执行；同一个 Session 可关联多个 Task（关联及上下文访问单独授权），而不是 Task 生命周期由 Session 决定。可选 Parent Task → Child Task 表达业务委派及依赖，子 Task 不自动继承全部上下文或权限，父任务完成由明确的结果契约决定。第一阶段采用最小合成任务图验证单节点及扇出/汇合，支持版本化增量关系；不要求实现完整动态 DAG 引擎或图数据库。

## 1. Task 主状态

本模块对总览中的示意状态机作一项细化：`PolicyChecked` 与 `DelegationIssued` 是有版本的审计事件，不强制成为每个 Task 必经状态；AS_SELF 任务未必发生委派。

```mermaid
stateDiagram-v2
  [*] --> CREATED
  CREATED --> ACCEPTED: admission authorized
  CREATED --> FAILED: admission rejected
  ACCEPTED --> RUNNING: bound attempt starts
  RUNNING --> WAITING_APPROVAL: blocked by approval
  WAITING_APPROVAL --> RUNNING: approval accepted and current authority verified
  WAITING_APPROVAL --> FAILED: required approval denied / expired
  RUNNING --> RECONCILING: effect outcome unknown
  RECONCILING --> RUNNING: safe to continue
  RECONCILING --> COMPLETED: confirmed terminal outcome
  RUNNING --> COMPLETED: required result verified
  RUNNING --> FAILED: non-retryable failure
  ACCEPTED --> CANCEL_REQUESTED: authorized cancel
  RUNNING --> CANCEL_REQUESTED: authorized cancel
  WAITING_APPROVAL --> CANCEL_REQUESTED: authorized cancel
  CANCEL_REQUESTED --> CANCELED: stopped, effects reconciled
  CANCEL_REQUESTED --> RECONCILING: unknown external outcome
  ACCEPTED --> EXPIRED: deadline exceeded
  COMPLETED --> [*]
  FAILED --> [*]
  CANCELED --> [*]
  EXPIRED --> [*]
```

- `CREATED` 到 `ACCEPTED` 表示控制面受理，不意味着 Worker 已启动；如果受理失败，拒绝回执可单独留审计，不产生已受理 Task/调度记录。
- `WAITING_APPROVAL` 表示没有可继续推进 Task 的获准动作、等待决策；如果将来允许并行无关分支，无关进展不应被一个审批无条件阻塞。v0.1 先用单待批动作测试。
- `CANCEL_REQUESTED` 代表显式取消已受理但不保证已停止；不把业务写入成功当成未发生，已确认或未知的副作用均需记录。在机制尚未验证的外部系统不承诺自动回滚。
- `COMPLETED` 由类型化结果、必需产物、目标端回执或明确结果契约决定；不是“Worker 说完成”。结果已完成仍可存在待投递 Delivery。
- 不从终态静默恢复；需要后续处理时创建明确关联的新任务。状态更新携带 expectedRevision/attempt generation；过期 Worker 或重复事件不能覆盖更新。
- 完整失败、超时、取消与审批冲突转移表在实现时补齐，特别是 RECONCILING 后的取消最终处置；任何非终态不得在未知写入尚未对账时宣称效果未发生。

## 2. 执行尝试与动作不是同一个对象

Attempt 可 ALLOCATED → LEASED → STARTING → RUNNING → PAUSED / SUCCEEDED / FAILED_RETRYABLE / FAILED_FINAL。Task 可以在同一 Attempt 上恢复，也可以释放 Worker 后由新的 Attempt 恢复；必须保留原动作 ID 与批准输入，不能因为重新调度就把已完成动作当成新动作。

Action 的建议状态：PROPOSED → PENDING_APPROVAL（如需）→ AUTHORIZED → DISPATCHED → CONFIRMED / REJECTED / OUTCOME_UNKNOWN。AUTHORIZED 表示当前获准，实际发送前仍执行 PDP/PEP 校验；OUTCOME_UNKNOWN 进入独立对账，需明确目标系统证据后决定继续、重试或停止。标准响应应区分“服务未受理”和“已受理但结果未知”。

## 3. 唯一受理 & 幂等边界

```mermaid
sequenceDiagram
  participant C as Caller
  participant A as Task Admission
  participant DB as Task / Receipt / Outbox
  participant S as Scheduler
  C->>A: CreateTask(submissionKey, intent)
  A->>DB: atomic accept Task + receipt + outbox
  DB-->>A: controlTaskId
  Note over A,C: first response lost
  C->>A: retry equivalent CreateTask, same key
  A->>DB: tenant+principal+command+key
  DB-->>A: existing controlTaskId
  A-->>C: original accepted result
  DB->>S: deliver scheduling intent
  S->>S: deduplicate scheduling independently
```

- 唯一受理键：`tenantId + authenticatedPrincipalId + command + submissionKey`。另记录规范化 intentHash，包括能力及输入版本。两入口（POST /v1/tasks、POST /v1/agent-messages:send）仅当表达同一 CreateTask 命令时共同使用此受理点；普通消息或推进已有任务不创建额外 Task。
- 相同键同一意图且仍有读取权限时返回原 Task ID；同键不同意图冲突，不覆盖；不同主体隔离。标注保留窗口，不能把超窗未知请求视为新建。
- Task、受理回执和待调度记录在同一受理持久化边界提交。调度消息可能重送，消费端必须独立去重。不会因客户端连接恢复自动创建新 Task。
- Downstream SendMessage 去重能力需独立协商；A2A Send 幂等非强制。外部写入使用独立 actionId，各目标端按其可验证的去重/对账能力处理，不承诺跨系统 exactly-once。

## 4. 审批契约：对具体动作，而不是整份 Plan

```mermaid
sequenceDiagram
  participant W as Worker
  participant T as Task / Approval
  participant U as Authorized Approver
  participant P as PDP / PEP
  participant X as Target
  W->>T: propose action + target + payloadHash + basis
  T->>P: current policy decision
  P-->>T: REQUIRE_APPROVAL
  T->>U: review exact action and basis
  U->>T: approve / reject
  T-->>W: durable receipt / resume eligibility
  W->>P: revalidate current action, receipt, authority
  P-->>W: allow exact current action
  W->>X: conditional write against approved target version
  X-->>W: real receipt
  W-->>T: outcome event
```

ApprovalRequest 与 Receipt 是独立资源，生命周期不依附聊天展示或 SSE；模型没资格将自己的回复转成批准。Receipt 固定批准人、actionId、targetRef、payloadHash、input/version、approvalBasisRefs、policyVersion、decision、expiresAt。批准前检查审批人资格与目前请求 revision；重复决定幂等，冲突决定拒绝。撤销/过期与竞态必须在实际执行点重验，且区分已发生动作的补偿。

GoalSpec / ContextSnapshot / Plan 可以提供可选版本审计引用。无关只读步骤调整且原批准动作、依据、当前授权保持一致时，无需因整个 Plan 换版重复审批。替换 artifact@v1 为 artifact@v2，或目标版本前置条件失效，不能沿用旧审批；如果无法证明兼容，重新核验并在需要时重审。目标版本检查必须与目标写入在目标端原子完成（或有真实等价机制）；不能以控制面早前读到的快照代替。

## 5. 查询、事件和断线恢复

- GetTask 返回当前授权可见投影、Task revision、状态、挂起审批和产物引用；不必返回 Harness 原始会话历史。
- 内部持久 TaskEvent 包含序号/因果关系，snapshot 与 revision 原子对应，从严格大于 revision 的位置追赶并持续 tail；必须处理 replay/live 交接间隙。历史过期则重新取快照并标明缺失。
- A2A 1.0 的 SubscribeToTask 在可订阅活动 Task 上首帧为当前 Task，随后状态/产物变化有序传输，到终态结束；已经终态时订阅不再等待，客户端转 GetTask。内部 revision 不伪装成协议标准游标。
- 观察连接断开不代表显式取消。Inbox 服务有独立消息关联、逻辑去重、投递重试与 ACK；终态 Task 不等于原 Agent 已收到结果。审批状态另有可查询事实源。

## 6. 候选 API

| 接口 | 契约 |
|---|---|
| POST /v1/tasks | 创建/受理任务；请求与状态变更分离；可返回持久 ID 及当前状态 |
| GET /v1/tasks/{id} | 当前授权可见状态、版本与关联产物 |
| POST /v1/tasks/{id}:cancel | 显式取消，不随客户端断开触发 |
| POST /v1/tasks/{id}:resume | 校验当前状态、恢复与审批依据、当前权限，必要时新 Attempt |
| POST /v1/tasks/{id}/delegations | 建立受限委派/Child Task 关联；与独立 Delegation 服务协作 |
| GET /v1/tasks/{id}/attempts | 按权限查询运行尝试及诊断引用 |
| GET /v1/tasks/{id}/actions | 查询动作与已确认/未知的外部效果，隐藏未授权细节 |
| POST /v1/approval-requests | 为明确待执行动作提出审批 |
| GET /v1/approval-requests/{approvalId} | 获取当前待批状态、批准依据、显示给获准审批人 |
| POST /v1/approval-requests/{approvalId}:decide | 带 expectedRevision、幂等键的决定；不直接执行动作 |
| POST /internal/tasks/{taskId}:create-attempt | Task/Scheduler 创建绑定与执行代际 |
| POST /internal/approvals/{approvalId}:validate-at-execution | PDP/PEP 检查当前真实动作与授权 |
| POST /internal/actions/{actionId}:reconcile | 使用目标端回执核对未知效果；不盲发写入 |

候选创建请求：

```json
{
  "requestedCapabilityId": "cap.validate-artifact",
  "capabilityVersion": "1.0.0",
  "inputArtifactRefs": ["artifact://input-01@v1"],
  "delegationId": "delegation-01",
  "submissionKey": "submit-01",
  "contractVersion": "1"
}
```

tenantId、callerPrincipalId 等由认证上下文取得。错误区分无权、请求冲突、状态过期、资源版本不匹配及未知结果；基础错误语义沿用总览。

## 7. 验收（全部为待执行测试）

| 场景 | 预期 |
|---|---|
| 受理提交前失败，再发同键请求 | 三类记录无半写入；重试成功后各一条 |
| 已受理、首响应丢失，从等价入口重试 | 返回相同 Task；持久受理与调度记录各一条 |
| 同键更换输入版本；另一主体使用相同键 | 前者冲突；后者隔离；不泄露原任务 |
| Worker 重启/替换并恢复 Task | Attempt 增加但 Task、动作与批准输入不变；旧代际回执无权推进 |
| 不相关 Plan 步骤调整 | 校验动作和依据兼容后实际写入一次 |
| 以旧 Receipt 换 artifact@v2；目标在检查后变化 | 旧批准无效或目标原子条件失败；验证真实写入日志为零 |
| 下游响应超时且无法确认动作效果 | 状态 RECONCILING，不产生盲重试/重复副作用 |
| 活动流断开、终态在订阅前或 snapshot-to-tail 间提交 | 同一 Task；按当前快照/终态 GetTask 收敛，流活跃时不遗漏终态；不新增 Attempt |
| 员工离线、组织任务完成 | 一个逻辑 Inbox 结果独立可送达/ACK |
| 用户显式取消但存在未知外部写入 | 不把取消请求误判为“效果未发生”；独立对账并记录实际结果 |

## 已确认的核心原则（2026-12-29）

1. Task 是持久的控制面事实源，Session/Attempt/Action/Approval/Delivery 分开建模；允许受限父子 Task，不把组织协同硬编码成固定工作流。
2. 创建任务幂等与动作效果幂等分别设计，结果未知必须对账；Worker 换实例不产生重复业务动作。
3. 审批绑定可核验动作及依据，执行前重新判定当前权限；服务端断线不取消 Task，结果投递独立闭环。

以上原则与图结构方向已确认；图的具体字段与接口在增补文档内仍为候选。进入 WorkerBinding & Event。

参考：[A2A 1.0 specification](https://a2a-protocol.org/v1.0.0/specification/)、[AWS 幂等 API 设计](https://aws.amazon.com/builders-library/making-retries-safe-with-idempotent-APIs/)、[RFC 9110 §13.1.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.1)。
