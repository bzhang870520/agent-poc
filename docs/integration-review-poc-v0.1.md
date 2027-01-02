# 控制面 v0.1｜跨模块一致性评审与最小 PoC 范围

状态：Review proposal，2026-12-29。五个模块的核心原则及 TaskGraph 方向已逐项确认；本页提出接口收敛决策及 PoC 边界，等待最终评审，不代表代码已经实现。

相关文档：[总览](control-plane-v0.1.md) · [身份](identity-assignment-v0.1.md) · [能力](capability-registry-v0.1.md) · [权限](delegation-policy-v0.1.md) · [任务与审批](task-approval-v0.1.md) · [任务图与 A2A](task-graph-a2a-v0.1.md) · [Worker 与事件](worker-binding-event-v0.1.md)。

## 1. 横向评审：需要收敛的接口和模型

| 编号 | 已发现的问题 | 建议的统一契约 |
|---|---|---|
| IR-01 | 概览将 CREATED、POLICY_CHECKED、DELEGATED 都作为 Task 状态；第四模块明确 AS_SELF 不必委派，且受理前失败不应写半条 Task | 公开的持久 Task 从 ACCEPTED 开始；未受理尝试由 admission/audit 记录（CREATED 可作内部瞬态但不公开）。PolicyChecked/DelegationIssued 是事件，不是必经状态。成功受理原子写 Task、回执、待调度记录。 |
| IR-02 | 有 Parent/Child Task 后再加 TaskGraph，容易让 Root、Graph、Node 各有独立且相冲突的状态机，导致重复创建任务 | Root Control Task 持有整体结果契约；Graph 持有 revision/关系；可执行 Node 引用 Control Task，状态为其投影。单节点根任务可直接复用 rootTaskId。依赖、数据流、委派、普通关联分别建边。节点就绪命令按 graphId/nodeId/nodeRevision 去重并检查输入，不能由两个 Join 事件各自创建一个 Task。 |
| IR-03 | 能力绑定候选 API 目前仅以 Agent 路径为主，但已确认 Workflow/Tool 等非 Agent 执行入口也可提供 Capability | CapabilityBinding 的通用资源必须以 providerPrincipalId + entryKind 为事实源。推荐 POST /v1/capability-bindings 统一创建；Agent 下的绑定接口为便利门面，共用同一幂等受理及权限检查，不能产生副本。MVP 先以 Agent、受控 Tool 两种入口验证。 |
| IR-04 | Task 对象中出现 taskId/controlTaskId，Worker API 还有 executionId/attemptId；a2aTaskId 是对端生成的 | 内部 Control Task 主键统一 controlTaskId（路径 {taskId} 指同一对象）；一次执行的主键统一 attemptId（候选 executionId 仅南向适配命名，不另立权威状态机）。runtimeInstanceId、leaseId 与 sessionId 独立。A2A Task ID 必须结合远端身份/接口租户边界记录。 |
| IR-05 | Registry 解析及 PDP 使用的 capabilityVersion 可能被 Worker 切换时悄悄替换；Grant、审批、Lease 也各有版本代际 | 固定 resolutionEvidenceId、definition/capability version、binding revision、实际 actor/授权上下文。GraphRevision 追图关系、TaskRevision 追状态、LeaseEpoch 防旧执行回执、PermissionEpoch 管授权，四者各自独立。审批针对动作和依据；policyVersion 是判定证据，恢复时必须用当前策略重新校验，不简单假定旧策略版本成立或只因任意版本变化就要求同意原动作。 |
| IR-06 | 双入口、分布式消息重投、Worker 重绑定与外部写回可能在多个层面发生重复 | 受理键（tenant/principal/command/submissionKey）、节点释放键（graph/node/revision）、消息/事件去重键和外部 actionId 是不同层级。分别校验实际效果，禁止用一个 ID 承诺全链 exactly-once。过期 Worker 只可留审计，真实效果由独立经授权的目标端回执对账。 |
| IR-07 | A2A Task 可能由根 Task 投影，也可能是图节点的对端交互；若直接把 contextId 当 graphId，会破坏不同 Agent 作用域 | Agent Card 的 skills 经可信 mapping 对应企业 CapabilityVersion；A2A protocol capabilities 不是业务能力。TaskNode 与远端 Task 通过 InteractionBinding 映射。对端 Task 可以是零或多次交互，不必每个节点都创建 A2A Task。Graph 不强制依赖自定义扩展。 |
| IR-08 | 总览、第四模块和第五模块对完成/取消/断线的描述有不同粒度 | 以 Task & Approval 的细化状态为准：ACCEPTED、RUNNING、WAITING_APPROVAL、CANCEL_REQUESTED、RECONCILING、COMPLETED/FAILED/CANCELED/EXPIRED。Task, Attempt, Action, Delivery 独立状态。显式取消只受理停止意图，有未知写入时先对账；观察连接断开不是取消，终态不等于送达/ACK。 |

建议本页确认后作 v0.1 的统一契约约束；专题文档保留细节，具体 API schema、错误码、持久化及状态转移在实现前明确。避免再创建一个独立中枢服务只为“同步”这些状态。

## 2. 最小 PoC：一张合成任务图、一条端到端受理路径

PoC 的目标不是展示聊天界面，也不是拼接五套完整业务系统。优先证明一项持久化企业任务能在异构执行环境下按权限、依赖、审批和断线状态可靠闭环。

```mermaid
flowchart TD
  E[Caller / Employee Agent] --> R[Root Control Task]
  R -. graph owner .-> T1[T1: prepare artifact@v1 - Tool Worker]
  T1 --> T2[T2: analyze - Remote A2A Agent A]
  T1 --> T3[T3: validate - Remote A2A Agent B]
  T2 --> T4[T4: combine - Tool Worker]
  T3 --> T4
  T4 --> AP[Approve exact synthetic publish action]
  AP --> X[Synthetic target ledger]
  X --> DONE[Terminal result and durable Inbox]
  DONE --> E
```

### 最小组件

第一阶段建议模块化单进程 + 持久化事务存储 + 可独立进程运行的 Worker/Agent 测试替身。逻辑边界保持可抽出；不以微服务数量或真实 LLM 回复衡量完成。

| 组件 | 只需要实现的能力 |
|---|---|
| Identity/Assignment | 合成 tenant、employee/organization/specialist/worker principals、明确关系及有效期 |
| Registry/Capability | 少量版本化 Capability、两个 A2A Card Skill mapping、一个 Tool Binding；成功和无匹配解析证据 |
| Delegation/Policy | AS_SELF / ON_BEHALF_OF、确定性允许/拒绝和需审批规则、受限委派及撤销；入口与动作执行点 PEP |
| Task/Graph/Approval | 单根四节点图、扇出/Join、节点只受理一次、Task/Attempt/Action 的最小状态及持久审批 |
| Runtime/Worker Gateway | 受控 Worker 注册/Claim、租约代际、开始/取消/回执、两个异构类型模拟适配器 |
| Agent Message Gateway | 选择一个标准 A2A binding（建议 HTTP+JSON），实现限定验收操作的真实协议适配；协议兼容由实际 binding 测试证明，不把模拟内部接口视为标准一致性 |
| Store/Event/Inbox | 原子受理、outbox、持久事件归约、快照和尾随日志、独立逻辑 Inbox/ACK |
| Workspace/Artifact | 合成不可变 Artifact 引用、版本与读权限；不实现完整文件服务器或 Sandbox 平台 |
| Target ledger | 可控测试目标，记录 actionId、input hash、目标版本、写入次数及回执；用于注入丢响应、并发和重启 |

所有业务数据合成；组织 Agent 的图生成用预先声明或确定性构建器代替 LLM。这样可复现实验，再后续接入真实 Planner 与 Harness。

### 最小阶段及交付

- **M0｜契约落地**：明确 8 个一致性项及字段、状态转移、错误语义（OpenAPI/类型规范按选定技术栈），建立测试 Fixture。
- **M1｜纵向闭环**：单 Task/单 Node + Tool Worker，提交受理、能力解析、授权、调度、事件、结果查询；证明身份和状态各自独立。
- **M2｜任务图与跨 Agent**：四节点扇出/Join，两个 Agent Card 与真实一种 A2A binding 对接（可用本地确定性 Agent 服务），异构 Tool Worker/Agent Worker 统一经控制面调度，验证输入输出契约映射。
- **M3｜治理与恢复**：注入故障、审批版本变化、撤销、Worker 过期、客户端断线和目标写回回执丢失；验证真实目标 ledger 计数与持久存储，而非最终消息。
- M0–M3 是否全部进入首次实现提交由评审确定；优先建立 M1 可执行验收，再逐步扩展 M2/M3。每一步可单独验证和回滚。

## 3. POC 验收门槛（未运行）

| Test | 注入条件 | 通过标准 |
|---|---|---|
| P01 受理幂等 | 相同命令并发提交、第一次成功响应丢失 | 一个 Root Control Task、受理回执、待调度记录；改变输入版本复用键冲突 |
| P02 图 Join | T2 先完成、T3 延迟；重复事件触发就绪 | T4 不提前启动；满足所有条件后仅受理一次 |
| P03 A2A Card 匹配 | 已核验技能映射，或仅声明 JSON 媒体类型无 typed schema | 正向选择合法 binding；缺少契约证据的候选不得假定匹配；记录证据 |
| P04 权限 | 发现成功但本次 Actor/Delegation 不允许；父级撤销 | 实际 Tool/目标调用数为零，审计拒绝；不能靠换 Worker 绕过 |
| P05 审批 | Approved artifact@v1、尝试换 v2；无关 replan；目标版本并发变化 | v2 用旧审批零写入；无关变化仍按原批准写一次；目标原子条件失败零写入 |
| P06 重绑定对账 | Worker A 写一次，回复丢失，lease 7→8，A 迟到 success | reducer 拒绝旧回执；经授权目标查询可确认原效果；真实写入仅一次，含糊 not-found 不重发 |
| P07 观察与投递 | snapshot-and-tail 间提交终态，客户端断线再连 | 同一 Task/Attempt，恢复当前事实；终态 Inbox 单独可查询、重投及 ACK |
| P08 进程故障 | durable acceptance 或目标回执写入后重启 | 复核持久记录与目标效果，恢复不重复创建/写入；不声称仅内存模拟已证明持久性 |

实际验收至少记录 task/attempt/actionId、graphRevision、resolutionEvidenceId、租约/权限代际、实际 target write count、Inbox logical delivery count；按固定注入场景执行。代码测试与正式 A2A conformance/安全/生产容量验证不是一回事。

## 4. 不纳入此 PoC

- 不接任何真实 HR、CRM/ERP、企业数据或外部付费服务。
- 不做通用可视化编排器、生产级多租户、微服务集群、长记忆、Ontology 构建、GOAP、生产 Sandbox、大规模 Workspace 文件服务。
- 不把任一 Harness 固化为控制面核心，也不宣称所有 A2A binding 或 Agent 互操作已通过。
- 不直接合并 main，不创建部署流程、密钥或公开运行服务。

## 5. 下一决策

先确认上述一致性收敛与实现范围。随后选择控制面技术栈；Worker 侧可独立采用多种语言和 Harness。技术栈选择不改变 TaskGraph、身份、业务协议与权限边界。评审建议优先可验证的事务、并发、API 契约及本地测试体验，而不是建设大而全的平台。
