# Enterprise Agent Control Plane｜接口设计 v0.1

**状态：五模块核心原则与 TaskGraph 方向已确认；横向一致性及 PoC 范围待评审** · 2026-12-29

目标：在不预设业务域、编程语言、数据库及 Harness 的情况下，定义员工 Agent、组织 Agent 和异构 Worker 之间可验证的控制面契约。本阶段只确定接口和所有权，不实现服务、部署、模型调用或业务写回。


## 模块评审导航

- [01 Identity & Assignment](identity-assignment-v0.1.md)
- [02 Capability & Registry](capability-registry-v0.1.md)
- [03 Delegation & Policy](delegation-policy-v0.1.md)
- [04 Task & Approval](task-approval-v0.1.md) · [TaskGraph 与 A2A 兼容增补](task-graph-a2a-v0.1.md)
- [05 WorkerBinding & Event](worker-binding-event-v0.1.md)
- [跨模块一致性评审及最小 PoC 范围](integration-review-poc-v0.1.md)：列出当前草案之间需要收敛的八项接口/状态决策，最终确认前不将候选视为正式实现契约。

## 1. 平面与信任边界

```mermaid
flowchart TB
  H[Human / Employee Agent] --> MG
  OA[Organization Agent / Planner] <--> MG
  subgraph CP[Control Plane]
    MG[Agent Message Gateway / Inbox]
    I[Identity & Assignment]
    R[Registry & Capability]
    P[Delegation & Policy]
    T[Task & Approval]
    S[Scheduler / Worker Binding]
    A[Audit / Event Store]
    WG[Worker Gateway]
    MG --> T
    MG --> I
    T --> R
    T --> P
    T --> S
    T --> A
    S --> WG
    WG --> T
  end
  subgraph EP[Execution Plane]
    W1[General Agent Worker]
    W2[Coding Agent Worker]
    W3[Tool Executor Worker]
    SS[Session / Checkpoint Store]
    WS[Workspace / Artifact Service]
    W1 --> SS
    W2 --> SS
    W1 --> WS
    W2 --> WS
    W3 --> WS
  end
  WG <--> W1
  WG <--> W2
  WG <--> W3
  W1 -. policy enforced at action .-> B[External business system]
  W3 -. policy enforced at action .-> B
```

- Intelligence Plane：员工/组织 Agent 理解事项、选择目标和规划；不是 Gateway 的职责。
- Control Plane：核实主体、能力、授权、任务生命周期、调度、审批及可审计结果。初始调度按已配置的 Agent Definition 和 Runtime Binding 确定，无需先调用 LLM。
- Execution Plane：Harness（如 DSH、ADK、自研 Runtime）、Agent Loop、Session、工具、Sandbox、Workspace。Worker 是执行宿主，不等同于 Agent 或 Tool。具体技术选型待定。
- 企业主数据系统仍是 Human、Position、Department 等的事实源；平台仅以稳定 ID 引用，不复制完整组织系统。
- 两个 Gateway 可同进程部署，但逻辑契约独立；部署拓扑不等于授权边界。员工侧 Worker 优先主动建立连接，无需暴露公网入站端口。

## 2. 对象、主键和事实源

| 对象 | 主键 / 关键关联 | 所有权与约束 |
|---|---|---|
| Principal / AgentIdentity | principalId / agentId，tenantId | 控制面；区分人、Agent、服务主体 |
| AgentDefinition | definitionId + version | 定义行为/运行要求，独立于身份及实例 |
| Assignment | assignmentId，agentId，组织主数据引用，validFrom/Until | 归属与有效期，不自动获得全部权限 |
| Capability | capabilityId + version，inputSchemaRef，outputSchemaRef，requiredActions | 业务能力语义，不等于 Tool 或 Agent |
| CapabilityBinding | bindingId，capabilityVersion，agentId/workerType，executionRef | 版本化执行入口，与 Capability 定义分离 |
| Delegation | delegationId，issuer，delegate，scope，allowedActions，constraints，validUntil，parentDelegationId | 授权链，委派不得扩大源权限，可独立撤销 |
| Task | controlTaskId，callerPrincipalId，capabilityId/version，inputArtifactRefs，delegationId，status，revision | 控制面持久化工作单元 |
| ExecutionAttempt | attemptId，controlTaskId，attemptNo，bindingId，leaseEpoch，state | 一次运行尝试，Worker 回执经控制面确认 |
| ApprovalReceipt | approvalId，controlTaskId，actionId，payloadHash，approver，decision，expiresAt | 具体动作的授权证据，不等于会话同意语句 |
| WorkerBinding | bindingId，harnessType/version，workerType，workerId，runtimeEndpoint，sessionRef，workspaceRef，definitionVersion，capabilityVersion，permissionEpoch | 路由、版本及执行关联，不授予业务权限 |
| Delivery | deliveryId，messageId，recipientPrincipalId，controlTaskId，state | Message Gateway / Inbox 的逻辑投递及重试 |
| Session | sessionId，harnessId，checkpointRef | Harness / Session Store；不等于 Task |
| Workspace / Artifact | workspaceRef / artifactId + version | 资源服务；Workspace 可被多 Session 经独立授权绑定，Artifact 不等同业务写入 |

Task、Attempt、Delivery、Session 使用不同 ID、不同状态机。控制面保留关联而不是吞并运行时内部状态。

## 3. 三层接口边界

以下是语义契约及候选 HTTP 路径，暂非完整 OpenAPI。所有 ID 均在租户范围内解析，调用方身份来自认证上下文，不信任请求正文中自称的 Principal；版本、输入边界及错误语义须在实现前细化。

### 3.1 北向：Human / Employee Agent / Organization Agent / 管理端

| 契约 | 候选接口 | 行为 |
|---|---|---|
| Identity | GET /v1/principals/{principalId}；POST /v1/agents；GET /v1/agents/{agentId} | 管理身份和 definition/version 引用 |
| Assignment | POST /v1/agents/{agentId}/assignments；GET 同路径；POST /v1/assignments/{id}:revoke | 归属与有效期管理 |
| Capability | POST /v1/capabilities；GET /v1/capabilities；POST /v1/agents/{agentId}/capability-bindings；GET /v1/agents/{agentId}/capabilities | 版本化能力与绑定 |
| Registry | POST /v1/registry/services；PATCH /v1/registry/services/{id}；POST /v1/registry/services/{id}:ingest-agent-card；POST /v1/registry/services/{id}:disable | 写入管理、摄取与禁用，需管理权限 |
| Discovery | GET /v1/discovery/agents；GET /v1/discovery/capabilities；POST /v1/discovery:resolve-capability | 查找经授权可见的能力；结果带解析证据，不构成执行许可 |
| Delegation | POST /v1/delegations；GET /v1/delegations/{id}；POST /v1/delegations/{id}:revoke | 受约束委派及撤销 |
| Message | POST /v1/agent-messages:send | 认证发送者、登记业务消息、路由及投递；按命令语义创建或推进 Task |
| Task | POST /v1/tasks；GET /v1/tasks/{id}；POST /v1/tasks/{id}:cancel；POST /v1/tasks/{id}:resume；POST /v1/tasks/{id}/delegations | 唯一受理、查询和显式生命周期操作 |
| Approval | POST /v1/approval-requests；GET /v1/approval-requests/{id}；POST /v1/approval-requests/{id}:decide | 待审批、查询、针对指定动作的决定 |
| Artifact | GET /v1/artifacts/{artifactId} | 返回经授权的版本化引用、元数据 |

### 3.2 内部控制接口（类型化命令与事件）

| 候选接口 | 所有者 / 输出 |
|---|---|
| POST /internal/registry:resolve-capability | Registry：ResolutionEvidence 或明确无匹配 |
| POST /internal/policy:check | PDP：allow/deny、reason、policyVersion、permissionEpoch |
| POST /internal/delegations:issue | Authority：有约束的 delegationId |
| POST /internal/scheduler:select-worker | Scheduler：符合约束的 Worker 候选 |
| POST /internal/tasks/{taskId}:create-attempt | Task：原子生成 attemptId、binding 与待调度记录 |
| POST /internal/approvals/{id}:validate-at-execution | Policy/Approval：当前动作许可或拒绝原因 |
| POST /internal/audit:append | Audit：不可由普通 Worker 覆盖的审计事件 |
| POST /internal/worker-bindings/{bindingId}:rebind | Scheduler / Task：显式重绑定、新 leaseEpoch，拒绝失效 Worker 回执 |

### 3.3 南向：Worker Gateway / Runtime

Worker 主动认证接入，接收控制面发出的绑定、开始、取消等命令，并返回状态、Lease 心跳及产物。具体 WSS、长轮询、HTTP 传输待选；下列为候选管理/适配契约，并不要求本地 Worker 提供公网 HTTP 服务。

| 候选接口 | 方向与语义 |
|---|---|
| POST /v1/workers:register | Worker → Gateway：类型、版本、支持的能力/隔离形态；登记不等于授权 |
| POST /v1/worker-leases:acquire | Worker → Gateway：领取绑定到主体/attempt 的短期租约 |
| StartExecution (executionId, attemptId, bindingId, leaseEpoch) | Gateway → Worker：执行指令；可通过已建立的双向连接投递 |
| POST /v1/executions/{executionId}:heartbeat | Worker → Gateway：存活、租约/代际校验 |
| POST /v1/executions/{executionId}/events | Worker → Gateway：有身份、attempt、序号的进展/产物/结果事件 |
| POST /v1/executions/{executionId}:reconcile | Worker / Gateway：恢复回执与已发生动作的对账 |
| POST /v1/executions/{executionId}:release | Worker → Gateway：释放执行租约；不删除 Workspace |
| CancelExecution (executionId, leaseEpoch) | Gateway → Worker：显式取消请求；回执与外部动作对账分离 |

## 4. Registry 生命周期（R-01）

```mermaid
flowchart LR
  REG[Registration Store: writable] --> ING[Ingestion / Validation]
  ING --> DISC[Discovery Projection: read-only]
  DISC --> RES[Resolution Evidence]
  RES --> PDP[Policy Decision]
  PDP -->|allowed| ROUTE[Gateway / Scheduler]
```

- 手工注册和自动摄取（如 Agent Card）是两种来源。注册管理、摄取校验、只读发现、解析证据四层分离。来源必须经过身份及可信性校验；不接受 Agent 自声明权限。
- 发现结果仅是候选。解析记录 registryRevision、sourceType/ref、capabilityVersion、protocolBinding、identityStatus、trustStatus、metadataObservedAt、staleAt、policyInputHash、resolutionEvidenceId；无匹配、过期及拒绝同样形成审计记录。
- 禁用阻止新解析；历史记录按当前读取权限访问。在途任务不静默切换端点，显式 rebind 并检查策略、permissionEpoch、leaseEpoch。紧急权限撤销应在真实执行点立即生效，不依赖 Registry TTL。

## 5. 状态与可靠性

### Task / Attempt / Delivery（R-02）

```mermaid
stateDiagram-v2
  [*] --> CREATED
  CREATED --> POLICY_CHECKED
  POLICY_CHECKED --> DELEGATED
  DELEGATED --> ACCEPTED
  ACCEPTED --> RUNNING
  RUNNING --> WAITING_APPROVAL
  WAITING_APPROVAL --> RUNNING: valid resume
  RUNNING --> COMPLETED
  RUNNING --> RECONCILING: unknown external outcome
  RECONCILING --> RUNNING: safe continuation
  RECONCILING --> COMPLETED: confirmed outcome
  RUNNING --> FAILED
  RUNNING --> CANCELED
```

图仅展示主路径；任意合法非终态可进入 FAILED / CANCELED / EXPIRED，具体取消与补偿条件待定义，不将正在发生的写入假定为可撤销。

Attempt：ALLOCATED → LEASED → STARTING → RUNNING → PAUSED / SUCCEEDED / FAILED_RETRYABLE / FAILED_FINAL；租约失效后旧 Worker 的状态更新不能推进新 Attempt。Delivery 单独维护待投递、已投递、ACK、重试、过期；SSE 断开不是 Task 取消，Task 完成也不等于消息已读。

Event envelope：eventId、tenantId、controlTaskId、attemptId（可选）、taskRevision、actorPrincipalId、occurredAt、contractVersion、causationId、correlationId、payloadHash。控制面归约类型化事件，不从 Worker 的自然语言最终回复推断最终业务成功。

### 任务创建幂等（R-03）

唯一受理点：POST /v1/tasks 和 POST /v1/agent-messages:send 只有在同为规范化 CreateTask 命令时才共用受理记录；普通消息或推进已有 Task 不属于新建。

客户端提交键：tenantId + authenticatedPrincipalId + command + submissionKey。相同键且意图相同、读取仍获授权时返回原 controlTaskId；相同键但输入版本/能力等意图变更时返回冲突，不覆盖；不同主体隔离。明确去重保留窗口，窗口外未知结果不能自动视为新提交。受理回执、Task、待调度记录在同一持久化边界内提交，调度消费仍须独立去重。

### 审批与动作（R-04）

ApprovalReceipt 绑定 taskId、actionId、actionType、targetRef、payloadHash、审批所依赖的输入版本/前置条件、policyVersion、approverPrincipalId、decision、expiresAt。恢复和每次实际执行前重新检查当前策略、委派、撤销与版本；审批本身不能扩大权限。

GoalSpec、ContextSnapshot、Plan 可由规划层提供可选的版本化审计引用；不强制每个 Task 具有 Plan。无关步骤重排且批准动作、依据和当前授权仍可验证时无需重复审批；变更有实质影响或无法证明兼容时重新核验并在需要时补审。需要目标版本未变化的写入，由目标端原子地检查版本与执行写入；不支持原子检查的适配器不得宣称可防止陈旧写入。

外部副作用使用独立 actionId 并由目标端支持幂等或对账。超时、跨系统结果不确定时进入 RECONCILING，不盲重试。不承诺跨系统 exactly-once。

### Task 查询、订阅与离线（R-05）

内部使用与持久日志原子对应的 Task snapshot + revision，从严格大于 revision 的日志位置追赶并持续 tail，不能有 snapshot-to-tail 或 replay-to-live 间隙。内部游标失效则重新获取快照，必要时注明历史不完整。不把内部 revision 作为 A2A 标准游标。

Task 与 A2A Task、Session 独立映射。A2A 1.0 SubscribeToTask 首帧为当前 Task，终态后结束流；已终态的订阅失败时使用 GetTask 获取当前状态和产物。断开观察连接不创建新 Task，不取消已有 Task。Inbox 持久化逻辑结果及 ACK，独立验证离线回传。

## 6. A2A 与双 Gateway 的边界（R-06）

| 业务协议 | 控制面映射 |
|---|---|
| Agent Card | Discovery 投影 |
| SendMessage | 经过认证的 Agent Message；创建或推进 Control Task |
| GetTask | 经读取权限校验的当前 Task 投影 |
| SubscribeToTask | 活动 Task 的有序状态与产物更新 |
| Artifact | 版本化产物引用，而非业务写回证据 |

Agent Message Gateway 负责消息信封、投递、Inbox、A2A 映射、ACK、重试、审计；目标业务判断由 Organization Agent 做，授权由 PDP/PEP 执行。Worker Gateway 负责执行连接、Lease、心跳、回收，不能代替业务消息路由。A2A Send 幂等是可选能力；首次响应丢失且下游没有确认去重/对账能力时标记未知，不靠重复 Send 猜测。

示例消息（完全合成，无业务域信息）：

```json
{
  "messageId": "msg-01",
  "targetAgentId": "agent-org-01",
  "controlTaskId": "task-01",
  "delegationChain": ["delegation-01"],
  "bodyRef": "artifact://input-01@v1",
  "idempotencyKey": "submission-01"
}
```

发送主体、reply-to 绑定由认证及已记录委托关系确定；不接受正文任意指定其他主体。外部 a2aTaskId 与 controlTaskId 显式关联。

## 7. 一次业务无关的调用链

```mermaid
sequenceDiagram
  participant E as Employee Agent
  participant M as Message Gateway
  participant T as Control Task
  participant O as Organization Agent
  participant R as Registry / Policy
  participant W as Worker Gateway / Worker
  E->>M: SendMessage (submissionKey)
  M->>T: CreateTask / receipt
  T-->>M: controlTaskId
  M-->>E: accepted
  M->>O: authorized message
  O->>T: proposed Capability
  T->>R: resolve + policy
  R-->>T: versioned evidence + decision
  T->>W: bind lease + start Attempt
  W-->>T: event / artifact
  Note over E,M: observation disconnected (Task continues)
  W-->>T: terminal receipt
  T->>M: terminal event + durable result
  E->>M: reconnect / GetTask
  M-->>E: current Task + authorized artifact
  M-->>E: logical Inbox result
  E->>M: ACK
```

## 8. API 行为约定（候选）

- 创建命令的成功受理与执行完成分离，采用 202 或 201 并返回可查询 ID；重复受理返回同一业务 ID。
- 参数/schema 不合法：400；未认证：401；授权不足：403（必要时隐藏资源存在性）；未找到经授权可见资源：404；重复键不同意图、版本冲突：409；异步执行结果未知通过 Task/Attempt 领域状态表达。
- 列表按租户与读取权限过滤；候选 cursor 分页，不用客户端提供的主体扩展过滤范围。明确 API 版本与 Capability schema 版本分别演进；禁止不兼容的静默替换。
- 记录的错误应带稳定领域错误码、correlationId 和允许范围内的说明；不能泄露其他主体的 Task 或证据。

## 9. 验收清单（建议，未运行）

使用合成 Capability 与产物 `artifact@v1`，不调用真实业务系统或 LLM。断言持久记录、审计、目标写入日志和实际启动次数，不只检查自然语言结果。

| 编号 | 注入条件 | 可观察结果 |
|---|---|---|
| AC-01 | 自动/手工注册；投影过期；禁用或无匹配 | 正负解析均带证据；拒绝新解析；历史记录按权限可读；在途不静默换端点 |
| AC-02 | 已受理后丢失第一个响应；通过同一键、等价入口重试 | 仍为同一 Task ID；一条 Task、一个受理回执、一条待调度记录 |
| AC-03 | 受理提交前失败；相同键改为 artifact@v2；不同主体同键 | 提交前失败不留半记录；重试一次成功；意图变化冲突；跨主体隔离 |
| AC-04 | 订阅前已完成；快照后接流前完成；活动流断开再连 | 已终态走 GetTask；活动订阅收到快照及随后的终态；不因观察断开新增 Task/Attempt |
| AC-05 | Worker 租约失效后显式 rebind，旧 Worker 迟到回执 | 拒绝旧代际回执；未知写入先对账；不重复业务动作 |
| AC-06 | 审批后仅改无关规划步骤；更换产物版本；恢复核验后目标版本变化 | 兼容重排仅一次写入；变更输入旧审批不得写入；目标端条件失败零写入 |
| AC-07 | 原员工 Agent 离线，组织 Worker 已完成 | Task 已完成且只有一个逻辑 Inbox 结果；送达/ACK 单独验证 |

实现阶段另加并发双提交、调度重复投递、撤销与执行竞态及真实 A2A binding 测试；当前只定义预期，不宣称生产可靠性已验证。

## 10. 暂不决定

具体业务域（CRM/报销等）、编程语言、存储和消息中间件、Harness 最终选型、Planner、API 实际传输与部署形态均保持开放。后续先确认接口和状态边界，再选一个合成 Capability 做最小纵向验证；不直接接入真实业务数据。

参考：
- [A2A 1.0 specification](https://a2a-protocol.org/v1.0.0/specification/)：协议映射、订阅和可选幂等。
- [Google Agent Registry data model](https://docs.cloud.google.com/agent-registry/data-model)：注册与发现投影分离的参考，不要求采用托管服务。
- [AWS Builders' Library: Making retries safe with idempotent APIs](https://aws.amazon.com/builders-library/making-retries-safe-with-idempotent-APIs/)：提交幂等设计参考。
- [RFC 9110 §13.1.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.1)：目标版本条件写入示例。
