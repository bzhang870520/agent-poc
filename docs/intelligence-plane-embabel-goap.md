# 智能平面候选｜Embabel 与 GOAP

状态：候选设计，待评审（2026-12-29）。不修改已确认的控制面五模块及 TaskGraph 事实源；不代表已选定 JVM 或 Embabel 运行时。

## 1. 参考证据与边界

[Embabel 官方](https://github.com/embabel/embabel-agent) 是 JVM Agent Framework（Kotlin 实现、Java API 友好）。[v1.5.6](https://github.com/embabel/embabel-agent/releases/tag/v1.5.6) 为本次核对的正式版本（12 月 23 日）。其 [规划文档](https://github.com/embabel/embabel-agent/blob/main/embabel-agent-docs/src/main/asciidoc/reference/planners/page.adoc) 描述 GOAP、Utility、Hybrid、Supervisor 等策略，GOAP 为默认的目标导向算法。Action 具备输入输出、preconditions、effects、cost/value；Blackboard 保存上下文对象，WorldState 是条件投影，Planner 寻找可达目标的路径，实际 Action 后重新评估条件，参见 [规划系统附录](https://github.com/embabel/embabel-agent/blob/main/README-appendix.md)。

这与本项目先前独立提出的 GoalSpec、ActionSpec、ContextSnapshot、Plan 与 Ontology 条件推理方向契合。但 Embabel 的 AgentProcess/Blackboard 不能直接成为企业控制面 TaskGraph、权限或外部业务事实源；其 Plan 不必天然是并行 DAG。默认可以逐步产生下一步行动，只有显式数据依赖、资源及冲突约束证明可并行时才形成并行图。

值得留意：[AgentSpaces 远程 GOAP 融合讨论](https://github.com/embabel/embabel-agent/issues/2133) 描述第三方把远程签名卡片映射为类型化 Action 的尝试；该 Issue 已转成社区 Discussion，不能当成 Embabel 已发布并验证的标准 A2A 多 Agent 联邦能力。

## 2. 与我们的三平面对齐

```mermaid
flowchart TD
  U[User intent] --> ORG[Organization Agent]
  subgraph INT[Intelligence Plane]
    ORG --> G[GoalSpec]
    ONT[Ontology / Business Facts] --> S[Versioned ContextSnapshot / Conditions]
    REG[Authorized Capability / Action candidate projection] --> P[Planner adapter: Embabel GOAP or alternate]
    G --> P
    S --> P
    P --> PP[PlanProposal / ActionSpec steps]
  end
  PP --> CP[Control Plane: validate graph patch, identity, policy and approval]
  CP --> TG[TaskGraph / TaskNode + Attempt]
  TG --> SCHED[Resolver / Runtime Scheduler / Message Gateway]
  SCHED --> EX[Execution Plane: DSH / ADK / AgentScope / Tool / A2A Agent]
  EX --> E[Verified result / Artifact / target receipt]
  E --> CP
  CP -->|authorized facts and current revision| S
```

- LLM 负责理解自然语言、必要时选择/生成结构化 GoalSpec；GOAP 在明确目标、候选动作及事实可表达时，非 LLM 搜索行动路径；不保证整个链路只需要一次 LLM 调用或总延迟必然更低。
- Ontology 建模定义、关系、事实及业务规则，ConditionProvider 读取或推理当前事实并返回证据与版本；规划引擎不直接修改权威模型。计划中的 Effect 是预测，并不代表外部动作实际成功。
- Capability Registry 是可执行能力目录；能公开给规划器的 ActionSpec 还须携带前置条件、效果和成本。ActionSpec 引用 CapabilityVersion，不等于 Capability 本身（多个 ActionSpec 可以复用同一能力）。
- GOAP 输出 PlanProposal，而非执行指令或越权许可。控制面验证 GraphPatch、当前 authorizationContext、依赖、版本、approval；只有受理后的 TaskNode/Control Task 经 Resolver 和 Scheduler 调度 Worker。
- 结果与证据回流 ConditionProvider，采用当前 ContextSnapshot/graphRevision 重新规划。无关 replan 不自动废弃已审批的原动作；事实/目标版本变化需验证当前授权及批准依据。已确认副作用不因重新规划重做。

## 3. 候选领域契约（不绑定算法）

| 对象 | 关键字段 |
|---|---|
| GoalSpec | goalId/version, desiredPredicates, requiredResultContract, constraints |
| ContextSnapshot | snapshotId/revision, observedAt, scopedFacts/ref, provenance/version |
| ActionSpec | actionSpecId/version, capabilityRef/version, input/outputSchemaRef, preconditions, expectedEffects, cost, constraints |
| ConditionProvider | 按事实/授权范围返回 TRUE/FALSE/UNKNOWN、证据版本；UNKNOWN 不能预设为 TRUE |
| PlanProposal | planId/revision, goalRef, contextSnapshotRef, actionSteps, dependencyCandidates, expectedFacts, rationaleRefs |
| Planner adapter | 接收上述类型化输入，返回 PlanProposal 或不可达/信息不足；首选算法和依赖仍未确定 |

需要关注的实施边界：Embabel 的完整 AgentProcess 可能自带 Action 执行循环和 Blackboard，不能默认能无副作用地只计算 Plan。下一步针对固定版本验证是否可单独调用或适配 GOAP planner；若无法稳定拆开，先参考 Action/Goal/Condition 模型并自研小型 GOAP 规划器，或将 Embabel 作为独立 Worker（动作仍通过控制面接口）。不要让 Embabel 与 Control Plane 同时拥有两套任务状态机。

## 4. 最小对比验证（不扩张当前控制面 M1）

在 [四节点合成任务图 PoC](integration-review-poc-v0.1.md) 的 M1 之后，新增可选规划实验；现有图可先由确定性测试构建器产生，以保证控制面验收不依赖 LLM。

| 验收 | 预期 |
|---|---|
| 给定 prepared=false，analyzed=false，validated=false，goal=published | 从已授权候选生成合适的行动序列/图提案，不能凭空发明未登记能力 |
| 同样 goal 但已有 validated artifact@v1 | 仅在证据和权限兼容时复用已有结果，跳过不必要工作 |
| 规划后撤销一个 Capability/Delegation | 执行点拒绝，重新取得授权候选并规划；旧计划不能提权 |
| 预期 Effect 与实际目标回执不符 | 条件保持 UNKNOWN/FALSE 或进入对账；不能提前启动依赖节点 |
| 两个候选路线耗时/费用不同、其中一条不可授权 | 授权是硬约束，成本排序只作用于可行路径 |
| 同一合成任务固定图、GOAP、LLM 规划的对照 | 记录规划时间、模型调用/Token、步骤数、成功率及重复业务动作；报告实际端到端差异，不预先宣称 GOAP 更快 |

## 5. 建议

优先 Java/Kotlin 环境下研究 Embabel 的 GOAP 模型与可替换 planner；面向本项目的核心仍为自己定义的 Objective/Capability/ActionSpec/TaskGraph 控制面。程序化规则、固定流程、GOAP、LLM 规划可长期并存，根据目标是否清晰、事实可表达、成本和安全约束由组织 Agent 选择。首个控制面 PoC 不强行依赖 Embabel 完整运行时。
