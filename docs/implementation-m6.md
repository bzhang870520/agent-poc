# M6 — GraphPatch: 同 Root Task 的安全动态重规划

## 目的与范围

M4/M5 已经验证由 Proposal 新建 TaskGraph；如能力代际改变，旧 Graph 被阻塞，先前只能新建图。M6 增加同一 Root Task 的结构版本更新：保留已完成事实，只替换尚未开始执行的候选节点。**不是任意 running workflow 热更新、不是取消远端副作用，不调用真实 LLM 或企业系统。**

```mermaid
flowchart TD
  subgraph R1[Graph revision 1]
    P[Prepare completed] --> A[Analyze remote: accepted, disabled]
    P --> V[Validate completed]
    A --> C[Combine waiting]
    V --> C
  end
  P --> SNAP[Current confirmed evidence]
  V --> SNAP
  REG[Current capability catalog] --> PLAN[Bounded GOAP remaining proposal]
  SNAP --> PLAN
  PLAN --> GATE[Independent compiler + expected revision + quiescence guard]
  GATE --> R2[Graph revision 2 / same Root]
  R2 --> L[New local Analyze]
  P --> L
  L --> J[New Combine]
  V --> J
  J --> ROOT[Root Completed + one Inbox]
  A -. superseded and canceled before lease .-> R2
  C -. superseded candidate .-> R2
```

## 接口与状态

1. `POST /v1/task-graphs/{graphId}:propose-replan`，输入 expectedGraphRevision。固定使用 BOUNDED_GOAP，不接付费模型；重新读取当前已接受计划的 Goal/seed、当前能力目录、已验证外部初始证据及 graph 所有完成节点产物。只接受本主体同租户已完成且 exact version/内容契约的 Artifact，去重精确 ref，不允许外部请求自报新事实。短事务取得快照后纯规划，保存绑定 graphId 和 expectedRevision 的不可变 Proposal；提案不创建/取消 Task 或调度 Worker。
2. `POST /v1/task-graphs/{graphId}:apply-replan`，输入 planId、expectedGraphRevision、patchKey。独立 gate 校验 proposal scope、目标/seed、catalog digest、完整 ActionSpec、前置条件和已确认 evidence；使用同一 M4 compiler。即使 graph_revision 未改变，只要一个节点在规划期间完成，evidence 集合变化也将旧提案判为 409。无可行路线/已满足/搜索受限不创建 Patch。Replan proposal 不能单独受理成新 Root。
3. 同一 proposal + graph + expectedRevision + patchKey 的成功重放返回当前 Graph（不新改图）；相同 proposal 换 key 冲突，graph 内 patchKey 不可用于不同 proposal。同一 revision 的并发提案仅一个竞争成功，旧 revision 409。重复受理 M4 原计划仍映射初始 Root。
4. `graphRevision` 表示结构演进，不等于 Task revision / Lease epoch / Permission epoch。Root 保持 RUNNING，提交 Patch 时追加 `GraphPatched` TaskEvent / Task revision；最后用当前 Task revision 递增至 COMPLETED，不假设固定 revision=3。
5. GraphView 显示当前 nodes、当前 edges、retiredNodes（历史 SUPERSEDED）、introducedRevision/retiredRevision、history（每一 graph revision 的 plan/terminal/patchKey/prior）。已取消的实际 Control Task 仍可按原 ID 查询，状态 CANCELED。历史 edges/input mapping 保留在数据库，当前 GraphView 仅呈现仍活动的边。

## 事务与安全并发

- M6 当前只适用于 planner-admitted **只读合成节点**（固定 M2 模板不支持此接口）。Root 行锁是图结构串行化点；Proposal 行和历史唯一键提供命令幂等。Apply 开始后在**同一数据库事务**锁定 root，针对活动节点的 dispatch/Task 行执行 `FOR UPDATE ... NOWAIT`。
- 原 Worker acquire 先锁 dispatch 后锁子 Task；complete 先锁 attempt/child，再锁 root。Patch 持 root 后不能阻塞等待这些行，否则可能和 Worker 循环等待。NOWAIT 冲突用 PostgreSQL SQLSTATE 55P03 精确映射 HTTP 409，整个事务回滚；其他数据库错误不伪装成锁冲突。第一次真实测试暴露 Spring 的 UncategorizedSQLException 被映射 500；已修复并通过同一行锁竞争测试。
- 如果存在任何 RUNNING（包括 lease 已过期）或其他未解决 Task/Attempt，拒绝 Patch。没有对账就不能声称远端运行停止；只允许退休 WAITING 或 ACCEPTED 且没有历史 Attempt 的节点。对已排队未开始节点原子设置 CANCELED、dispatch consumed 与 TaskEvent；未受理候选仅标记退役，不新造 Task。已完成节点、Artifact、Attempt、RuntimeEvent、A2A receipt 保留，不重做。
- 对新提案生成 revision-qualified Node ID，例如 r2-analyze-local；新 Task/Attempt 不复用旧 ID，已有已完成源节点的 exact artifact/version 以显式依赖边绑定给新节点，外部 evidence 保留为版本化输入绑定。旧节点不可再被 scheduler 领用，旧已应用事件仅允许原幂等重放。
- History 的 planId 唯一、patchKey scope、prior FK、终点 FK、节点版本区间 CHECK 由数据库约束保障。Structural CAS、retirement、history、TaskEvent、outbox release 同事务提交。不会产生第二个 Root、第二个 Inbox 或遗漏已确认的产物。

## 真实验收

2026-12-29 14:30 CST；Java 25.0.5.1 / Spring Boot 4.2.0 / Maven 3.9.12 / 独立真实 PostgreSQL 14.25。执行 `mvn -B -o -Pembabel test`（离线 Maven cache）。**41 tests, 0 failures, 0 errors, 0 skipped，BUILD SUCCESS**（含 M1–M5 原 34 项、M6 新 7 项）。未再次调用真实模型。

| 场景 | 可观察结果 |
|---|---|
| 远端 Analyze 能力失效，Prepare、Validate 已完成 | 同 root/graph 从 revision1 到 revision2；复用这两份 v1 Artifact，取消未租用 Analyze、退役旧 Combine，仅执行 local Analyze 和新 Combine，四个真实 Attempt、一次 A2A（已完成 Validate）、一条 Root Inbox；旧完成回执可重放 |
| 两个并发 Patch + 再次重规划 | 同 expected rev 只有一个 201，另一个 409；远端能力重新启用可显式生成 revision3，不重做已完成 Prepare，Root revision5 完成 |
| 规划期间完成新节点 | graph revision 不变，snapshot evidence 变化，旧提案原子拒绝；无退休副作用 |
| 正运行或 lease 已过期 | 未对账前拒绝替换，不假定远程已停止 |
| 真实锁竞争 | 独立事务持有 dispatch row，Patch NOWAIT → 409；释放后同提案可显式重试；无死锁、无部分退休 |
| catalog 改变 / 注入 governed capability | 旧提案 409；篡改 ActionSpec 写能力 422；零新 governed action，原图保持 |
| Spring 服务重启 | 同一 PostgreSQL 保留 revision2、取消 Task、图历史；重放 Patch 不重复，继续局部执行，Root 一次完成 |

[OpenAPI M6](../api/m6.openapi.yaml)。新增 `cp_graph_revision_history`、`cp_graph_replan_proposal`，扩展 graph_revision 和 cp_graph_node 的 introduced/retired revision。启动 SQL 为隔离 PoC 演进，不是生产 migration 或多节点高可用启动方案。

## 未覆盖、下一阶段

M6 特意不支持已运行节点热切换或跨系统执行恢复；需要明确协议取消结果、持久化交互 correlation、目标侧 no-effect 证据或回执对账。M3 单动作 governance 与 M6 只读 Graph 仍是不同 slice，不宣称副作用图已获得全面保障。Registry 目前为固定 fixture；真实跨 Agent 消息收发、A2A server-side projection / 订阅与持久化 remote Send intent、独立执行 Session/Worker 仍待完善。建议后续优先实现 A2A dispatch intent + reconciliation，之后扩展跨 Agent 的动态协同。
