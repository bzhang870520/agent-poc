# 04a｜TaskGraph 与 A2A 兼容设计

状态：图结构方向已获确认（2026-12-29）；本页的对象字段、状态、接口和测试仍为候选设计。细化 [Task & Approval](task-approval-v0.1.md) 与 [Capability & Registry](capability-registry-v0.1.md)，不要求实现图数据库、固定 DAG 工作流或新的 A2A binding。

## ADR-04a：内部以任务图协调，外部以 A2A 任务交互

```mermaid
flowchart TD
  ROOT[Root Control Task / TaskGraph]
  ROOT -. owns graph .-> T1[Node 1: prepare input]
  T1 -->|artifact input at v1| T2[Node 2: analyze]
  T1 -->|artifact input at v1| T3[Node 3: validate]
  T2 -->|analysis artifact| T4[Node 4: combine]
  T3 -->|validation artifact| T4
  T2 -. resolution .-> SKA[Agent A / Agent Card skill]
  T3 -. resolution .-> SKB[Agent B / Agent Card skill]
  SKA -. A2A Message / Task .-> A2A1[Remote Task A]
  SKB -. A2A Message / Task .-> A2A2[Remote Task B]
```

业务无关示例：Employee Agent 委派组织 Agent 完成产物，组织 Agent 将输入准备、并行分析/验证及汇总表达为任务图。单一工作单元可视为只有一个节点的图；仅内部原子 Tool 调用不要求单独创建跨 Agent Task。

### 内部对象与所有权

| 对象 | 关键字段（候选） | 说明 |
|---|---|---|
| TaskGraph | graphId, rootTaskId, graphRevision, goalRef, statusProjection | Root Task 拥有图和闭环契约；Graph 不另建相冲突的最终状态 |
| TaskNode | nodeId, graphId, nodeRevision, nodeKind, goalRef, capabilityRequirement, inputBindings, outputContractRef, controlTaskId（已受理时） | 图中的可调度工作单元；节点的实际任务状态来自对应 Control Task |
| TaskEdge | edgeId, sourceNodeId, targetNodeId, edgeKind, completionCondition, outputToInputMapping, contractVersion | 关系、依赖或产物映射；不是授权传播 |
| CapabilityRequirement | capabilityId, versionConstraint, inputSchemaRef, outputSchemaRef, optionalProviderConstraints | 图节点需要的业务能力；不预先固定 Agent 或 Worker |
| A2AInteractionBinding | interactionId, localControlTaskId, nodeId, remoteAgentId, remoteEndpointBindingRef, tenantScope, a2aTaskId（远端生成后）, a2aContextId, correlationId, capabilityVersion, resolutionEvidenceId | 跨协议交互的映射表，与执行 Attempt 独立；一个节点可有零或多个交互 |

Root Control Task 是整体目的和结果的事实源。TaskGraph 记录版本化关系，已受理的可执行 TaskNode 引用一个现有的 Control Task，不重复发明第二套 Task 状态机。若根任务本身就是单一工作单元，可由唯一节点引用根 Task。尚未受理的候选节点只是图上的提案，不应提前启动 Attempt。

- TaskGraph 可以通过明确的 GraphPatch 动态扩展或修订，不要求先生成完整静态 DAG。
- MVP 对实际阻塞执行的 DEPENDS_ON / DATA_FLOW 依赖保持有向无环，避免死锁；其他类型关系不需要一概按 DAG 建模。循环或回退作为明确的运行时迭代/新增节点（保留历史），不盲目重启已经完成的 Task。
- 子 Task 关联、依赖边、数据边、委派边分别建模；不能把层级关系树作为完整依赖图。

### 边的语义

| Edge kind | 解释 |
|---|---|
| DEPENDS_ON | 上游满足明确结果条件后，释放下游候选工作；不假定所有上游都必须成功 |
| DATA_FLOW | 从上游输出端口/Schema 到下游输入端口；绑定确定的 Artifact 版本并独立鉴权 |
| DELEGATES | 表示实际 Task 委派关系及 Delegation 引用；不自动传递权限 |
| RELATES_TO | 仅表示业务/审计关联，不阻塞调度 |

下游 Join 在所要求的上游结果与版本全部满足时才成为可调度节点；Policy/Approval 仍有独立校验。图不定义每一步真实工具调用，局部循环和内部规划仍属于 Harness/Agent。

## 1. Agent Card 与 Capability 兼容映射

依据 [A2A 1.0 §4.4](https://a2a-protocol.org/v1.0.0/specification/#44-agent-discovery-objects)：

| A2A 字段 | 本平台语义 |
|---|---|
| AgentCard.name / description / version | 经摄取验证的 Agent 元数据；Agent 身份从可信注册/认证建立，不以名字或 Card 声明代替 |
| AgentCard.skills[].id / name / description / tags | 外部 AgentSkill 发现候选；映射至已定义的 CapabilityId/Version 和 CapabilityBinding |
| AgentSkill.inputModes / outputModes | 媒体类型支持；不是完整的业务强类型 input/output Schema |
| AgentCard.supportedInterfaces | 协议绑定、版本和端点候选；经可信注册验证 |
| AgentCard.capabilities | A2A 协议能力（例如流式、推送、扩展支持），与企业业务 Capability 分离 |
| securitySchemes / securityRequirements | 交互认证要求；不能代替企业 Policy 的权限决定 |

因此一次匹配应使用：

```text
TaskNode.capabilityRequirement
  -> Capability Registry (typed contract, version)
  -> verified AgentSkill mapping / Binding
  -> Policy (current actor, delegation, resource)
  -> Gateway (A2A or internal invocation)
```

不能只按描述关键词匹配一个 Card 就认为业务输入输出契约满足。外部 Skill 缺少明确 typed schema 时，必须登记经验证的映射/适配契约；不满足或未知则解析失败或待人工补齐。组织 Agent 可提出语义匹配候选，Resolver 做确定性校验；调用方凭当前授权实际访问目标。

## 2. A2A Task 只是跨 Agent 交互投影

[A2A 1.0 §4.1](https://a2a-protocol.org/v1.0.0/specification/#41-core-objects) 的 Task 有 server-generated id、contextId、status、artifacts、history、metadata。它不是依赖图协议；Message.referenceTaskIds 是上下文引用，不是可执行的依赖关系或 Join 条件。

| 本平台 | A2A 接入 |
|---|---|
| Root Task | 对外可投影为一次 A2A Task（若调用通过 A2A 受理），内部图仍由控制面维护 |
| TaskNode / Control Task | 可产生跨 Agent A2A 交互；内部 Tool/Workflow 节点不必有 A2A Task |
| A2A Task ID | 对端生成并记录，与 endpoint/tenant/remote identity 一起确定作用域，不假定跨服务全局唯一 |
| contextId | 对端交互上下文；不当作 graphId、Harness Session ID 或权限域 |
| referenceTaskIds | 有权限且适用同一对端语义时提供关联上下文；不传递完整内部图关系 |
| Artifact | 按映射适配产物引用与格式校验；只向合法接收方公开允许内容 |
| Task status | 将内部状态映射至协议状态；保留内部 reconciliations/approval/attempt 细节，不宣称 A2A Task 完成就是业务 Root Task 完成 |

外部 SendMessage 可能立即返回 Message，亦可能返回 Task；仅在收到 Task 时获得该 a2aTaskId。不要先假设每个节点恰好一个远端 Task：一个节点可以有多个独立交互，多个 Attempt 可以关联同一个远端 Task 的继续观察/恢复；重新绑定不自动另发 Send。首次响应丢失时遵循受理幂等和下游对账规则，不凭 contextId 猜测远端结果。

如双方确需共享图关联，可定义 versioned optional A2A Extension/metadata（例如 graphId/nodeId 引用），遵循 [§4.6 extension negotiation](https://a2a-protocol.org/v1.0.0/specification/#46-extensions)，不要求所有 A2A Agent 理解私有图结构。默认接入不依赖扩展；不泄露完整企业任务图、私有上下文或其他主体 ID。

## 3. 图的控制面和智能面边界

```mermaid
sequenceDiagram
  participant OA as Organization Agent / Planner
  participant CP as TaskGraph / Task Control
  participant R as Resolver / Policy
  participant S as Scheduler / Gateway
  OA->>CP: propose GraphPatch(expectedRevision)
  CP->>CP: validate edges, input contracts, current graph revision
  CP->>R: resolve ready node requirement and authority
  R-->>CP: eligible binding + evidence / denial
  CP->>S: ready TaskNode / ControlTaskId
  S-->>CP: Attempt and typed result event
  CP->>CP: bind exact artifact version and evaluate Join
  CP-->>OA: visible graph progress / unresolved nodes
  OA->>CP: propose revised graph if needed
```

组织 Agent/Planner 负责目标分解和提出变更；控制面持久化版本化图、验证命令及依赖；Scheduler 只处理已就绪且授权的执行单元。GraphPatch 带 expectedRevision，提交冲突应重读并重规划。图版本变更不能覆盖已经执行的动作结果；回退或替换通过显式新增节点、关系或取消，审批继续按具体动作和依据判定。

候选接口（本轮不定架构语言或存储）：

| 接口 | 行为 |
|---|---|
| GET /v1/tasks/{taskId}/graph | 读取当前经授权的图投影、revision、节点与边 |
| POST /internal/task-graphs/{graphId}:apply-patch | 验证类型与依赖、当前权限、期望版本；原子应用版本化增量 |
| POST /internal/task-graphs/{graphId}:resolve-ready-nodes | 评估依赖和输入是否已满足（不直接启动 Worker） |
| POST /internal/tasks/{taskId}:create-attempt | 复用现有受理与调度契约，记录 graphId/nodeId/revision 的关联；权限与 Lease 独立 |
| GET /v1/tasks/{taskId}/attempts | 保留已有接口；跨 A2A 交互映射在授权范围内查询 |

## 4. 验收（待执行）

| 场景 | 预期 |
|---|---|
| T2、T3 同时就绪，绑定两个不同 Agent Card 的 Skill | 产生独立解析证据及交互映射，两节点均不需要知道对端 Harness |
| Card 声明接受 application/json，但没有已核验 input schema | 不能仅凭媒体类型认定满足强类型 CapabilityVersion；未适配时拒绝解析 |
| T2 完成，T3 仍未满足 Join 条件 | T4 不启动；T2 的产物可追溯；Root Task 未完成 |
| T3 失败后显式重规划；T2 结果未变 | 保留 T2 历史/产物；新增或重新绑定 T3 的合法 Attempt，不重跑 T2 已确认动作 |
| 另一个图更新使用旧 graphRevision 或引入阻塞环 | 版本冲突或图校验拒绝；不产生半提交节点与重复执行 |
| 外部 Agent 不支持私有 Graph Extension | 标准 A2A Send/GetTask/Artifact 路径仍可用；内部图关系不丢失 |
| 两个 Agent 返回相同 a2aTaskId | 通过已记录远端身份和交互作用域区分；不串节点、不串权限 |
| 已完成节点的上游 Artifact 版本后续变化 | 明确新图 revision 及影响范围；不能静默覆盖旧批准输入，必要时重新核验/审批 |

本页是设计及预期验收，不是 A2A 官方 TaskGraph 规范或已验证运行能力。下一模块 WorkerBinding & Event 应从可运行节点对应的 Control Task 生成 Attempt，而不是直接拿整棵图交给 Worker。
