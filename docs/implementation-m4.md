# M4 — Intelligence Plane: PlannerPort + GOAP + TaskGraph

## 选择与参考

对照固定版本 Embabel v1.5.6（官方源码 commit `812e99f727b7c506f38e0728fcfbea7bb1ee5fb6`）：

- [AStarGoapPlanner](https://github.com/embabel/embabel-agent/blob/812e99f727b7c506f38e0728fcfbea7bb1ee5fb6/embabel-agent-api/src/main/kotlin/com/embabel/plan/goap/astar/AStarGoapPlanner.kt#L42) 是 Kotlin internal A* 实现，[DefaultPlannerFactory](https://github.com/embabel/embabel-agent/blob/812e99f727b7c506f38e0728fcfbea7bb1ee5fb6/embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/support/DefaultPlannerFactory.kt) 可通过 SPI/ProcessOptions + WorldStateDeterminer 创建 planner。因此有未来独立 adapter 的入口，而不必把完整 AgentProcess 作为企业控制面。
- [OptimizingGoapPlanner](https://github.com/embabel/embabel-agent/blob/812e99f727b7c506f38e0728fcfbea7bb1ee5fb6/embabel-agent-api/src/main/kotlin/com/embabel/plan/goap/OptimizingGoapPlanner.kt#L44) 的多个 UNKNOWN 分支仍有 TODO。这是源代码核对结论，并未运行 Embabel 或断言它在所有调用路径都会触发此分支。
- 选择自研边界清晰、轻量的纯规划器作为第一实现，参考 Embabel Goal/Action/WorldState/Planner 模型，保留可替换接口。没有引入 Embabel jar、AgentProcess、Blackboard、LLM 客户端；未来 Embabel 应先在独立 adapter 中验证 UNKNOWN 映射、cost 语义、搜索界限和依赖，不得引入第二个执行事实源。

## 结构

```mermaid
flowchart TD
  GOAL[Registered GoalSpec] --> PLAN[PlannerPort: bounded GOAP]
  FACT[ConditionProvider: authorized evidence] --> SNAP[Immutable ContextSnapshot TRUE/FALSE/UNKNOWN]
  SNAP --> PLAN
  REG[Capability/ActionSpec catalog] --> PLAN
  PLAN --> PROP[Persisted PlanProposal]
  PROP --> CHECK[Independent control-plane compiler]
  SNAP --> CHECK
  REG --> CHECK
  CHECK --> GRAPH[TaskGraph / TaskNode / Attempt]
  GRAPH --> EXEC[Worker / A2A / local fixture]
  EXEC --> ART[Verified artifact]
  ART --> FACT
  GOV[M3 delegated write / Approval / target PEP] -. separate action authority .-> EXEC
```

1. `POST /v1/plans:propose` 依据受理主体、登记 GoalSpec、精确 seed reference 及可选已验证 Artifact refs 得到不可变快照和候选。Proposal 落表，但没有 Task/Attempt/dispatch；重复 propose 表示新提案。
2. `PlannerPort` 只做纯计算。GoapPlanner 为有界 uniform-cost search（A* h=0），适用正向 predicate、单调正向 effect、正整数 cost 的有限模型；不实现负前置条件、删除效果、资源冲突、概率、条件副作用。UNKNOWN 与 FALSE 均不能满足正向前置，不把模型预测写入实际事实。最多 32 actions/32 predicates/4096 expanded states，明确 FOUND / ALREADY_SATISFIED / UNREACHABLE / SEARCH_LIMIT。
3. `POST /v1/task-graphs:admit-plan` 单独受理。控制面重读 proposal、重新取得当前目录与有权证据，检查 goal/snapshot、catalog digest、能力/动作版本及每一步完整 ActionSpec、预条件、总成本、终点和所有节点的依赖连通性，**不复调用 planner 作为验证**。伪造 capability、乱序、缺失证据或无关动作不受理。每个 proposal 最多生成一个 Graph，同键恢复，不同键冲突。ALREADY_SATISFIED 不新建 Task，返回已有证据并由调用方读取；不可达或 SEARCH_LIMIT 也不能执行。
4. Compiler 按每个前置 predicate 的生产节点/已验证 artifact 建立 DATA_FLOW/依赖，而非简单串行化 planner 返回的线性序列。对合法单调只读 fixture，同源 prepare 后分析与验证可并行，汇总需两份实际完成结果。目标可为 prepared、analysis、validation、combined，Root 终点来自独立校验后的 proposal，不再固定 combine。
5. GraphService 继续使用 M2/M3 的 Control Task / Attempt / Artifact / Inbox。Catalog revision 被固定在计划节点；当前禁用或代际改变阻止新领取和新完成事件。即使重新启用也不会静默重新绑定旧计划节点，GraphView 提示 blockedReason；可显式新规划使用旧图中已确认的可见产物。历史回执和完成节点保持可读。
6. ConditionProvider 只承认同 tenant、同 caller、同 seed/version、已完成 GraphNode 的 Artifact 及确定性输出契约，记录 predicate/artifact/version/Task/content hash。输入的合成 seed 是由 server 校验格式的 fixture reference，不是实际文件。未提供证据的事实 UNKNOWN。Root 复制产物不冒充具体 Node 的事实。规划后重新读取/核对证据；不让用户自报 TRUE。

## 真实运行：不同目标与候选方案

| 输入条件 / 目录 | GOAP 提案（抽象 cost，不是人民币/耗时） |
|---|---|
| 无复用，goal.combined | prepare(1) + analyze(2) + validate(2) + combine(1)，cost 6，4 节点 4 依赖 |
| 已有同源 prepared v1 + validation v1 | analyze(2) + combine(1)，cost 3，2 节点，复用两份版本化证据 |
| goal.analysis，默认 | prepare + remote analyze，cost 3 |
| goal.analysis，禁用远端 analyze | prepare + analyze-local，cost 9；真正执行本地替代，不产生 A2A interaction |
| 远端与本地分析均禁用 | UNREACHABLE，零新任务 |
| validation 已由合法证据满足 | ALREADY_SATISFIED，零新执行 |

五候选纯 Java GOAP 样本：500 次 warmup、2000 次本地计时，目标 combined，4 个 UNKNOWN；本次 P50 **4.46 μs**、P95 **7.04 μs**、6 expanded states。仅 `PlannerPort.propose` 的当前 JVM 小型合成用时，无数据库/HTTP/LLM；没有计入证据读取、规划入库、图编译、Agent 执行或端到端耗时，不是与 Embabel/LLM 的性能对比，也非生产 SLA。

## 验收记录

2026-12-29 13:39 CST；Java 25.0.5.1、Spring Boot 4.2.0、Maven 3.9.12、独立真实 PostgreSQL 14.25。执行 `mvn -B test`（本次离线 Maven cache）。**27 tests, 0 failures, 0 errors, 0 skipped — BUILD SUCCESS**。

| 新增 M4 验收 | 结果 |
|---|---|
| 纯规划 4 项 | 不同长度路径成本最小、排序可重复；UNKNOWN/FALSE 不隐式满足；不可达/已满足/有界；局部计时正确性断言 |
| 规划图与复用 | Proposal 未创建任务；独立验收后 diamond 真实 HTTP A2A 两分支、实际完成才 join；合法复用两产物执行两节点；错主体/版本/seed 拒绝 |
| Catalog/替代路径 | Proposal 后目录变化拒绝旧图；新提案真正使用本地能力；无路线不受理 |
| 伪造提案 | 修改持久化 ActionSpec 注入 governed 写能力被 422 拒绝，数据库无 Task/Action/dispatch |
| 当前能力代际 | 禁用及重新启用旧节点均不可领取；已租用只读节点新结果被拒绝，旧完成证据可显式用于新提案 |
| 并发受理 | 四个并发请求仅生成一个 Root/Graph/dispatch；终点 prepare 也可完成 |
| 重启 | Proposal 保存在 PG，Spring ApplicationContext/HTTP 服务重启后能受理及重放，仅一个 Graph、Attempt、Inbox |
| M1–M3 回归 | 17 组全部通过 |

[OpenAPI M4](../api/m4.openapi.yaml)。增加 `cp_planning_catalog`（fixture enablement + revision）、`cp_plan_proposal`（JSON immutable evidence/snapshot/proposal）、`cp_graph_plan`、`cp_plan_node`；Graph revision 仍为 1。固定 M2 graph 继续支持并不受 M4 fixture catalog 管理。结构来源和代际可从 GraphView 检查。

## 未覆盖与下一步

- 此处为只读 fixture ActionSpecs，不等于通用 ontology provider、动态 DAG patch 或自动替换正在执行的旧图。新规划创建新 graph，不会自动取消旧图或处理全局资源冲突。必须在真实副作用重规划中沿用同一 Action ID 并先对账，M3 仅为单动作验证。
- 当前 graph Worker 领取与新事件接收执行目录 gate；已领取 Worker 尚可能在拒绝回执前发出只读 A2A 请求。不是全面 remote PEP；真实外部副作用必须使用 M3 类独立执行点重验和目标侧保护。
- 尚无 Embabel 二进制运行验证。建议下一步 M5 保持算法和治理边界，做 Embabel adapter / LLM 结构化 Goal 与生成 PlanProposal 的比较；必须通过同一个独立 compiler。用固定测试集比较规划成功率、不可行/越权拒绝率、重复动作、模型调用次数/token、端到端延迟，而非预先假设 GOAP 或 ReAct 更优。
