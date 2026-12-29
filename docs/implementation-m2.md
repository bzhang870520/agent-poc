# M2 — TaskGraph + A2A（无 LLM）

## 范围

基于 M1 实现一个**业务无关、固定图模板**，不引入 OpenAI API Key，不绑定 Embabel / GOAP / 具体 Harness。图模板只是验证 Control Plane 的确定性协调；动态 GraphPatch、任意 DAG 验证和规划器集成不在此切片内。

```mermaid
flowchart LR
  T1[prepare / Tool] -->|prepared v1| T2[analyze / Agent A]
  T1 -->|prepared v1| T3[validate / Agent B]
  T2 -->|analysis v1| T4[combine / Tool]
  T3 -->|validation v1| T4
  T4 --> R[Root Task + one Inbox result]
```

- `POST /v1/task-graphs`：提交固定模板，同一 tenant、caller、submissionKey、输入只创建一个 Root；改变输入或与 M1 Task 复用 key 返回 409。内部 Node key 使用保留前缀。
- `GET /v1/task-graphs/{graphId}`：经主体范围校验的状态投影。Graph 的结构版本为 1，Node 的状态源于 Control Task；未释放节点仅为 WAITING 投影。
- `POST /v1/worker-leases:acquire?profile=graph-v1`：显式绑定图 Worker；默认 m1 不会误领图节点。此处是合成绑定选择，不是自报权限或完整 Worker Registry。
- GraphWork 携带明确的输入名、Artifact ID、版本及合成内容。上游 Artifact 一旦提交不修改，分支同取 prepare 的 v1，combine 取得两份不同的输入。
- 完成 Node 时：已有 Task revision、Attempt lease、事件幂等校验仍生效。事务内记录 Artifact、远端交互报告、TaskCompleted，再锁定 Root 释放已满足依赖的节点。两个分支并发提交时，Root 行锁使后一事务能看到前一事务已提交的结果；仅候选节点 controlTaskId 为空才可创建一个 Task 和 dispatch。Root 没有额外的 Worker Attempt，最终从 combine 生成独立 Root Artifact；四个子节点不会额外发送 Inbox。

## A2A 兼容的边界

依据 [A2A 1.0 §4.4 Agent Discovery](https://a2a-protocol.org/v1.0.0/specification/#44-agent-discovery-objects) 与 [§11 HTTP+JSON](https://a2a-protocol.org/v1.0.0/specification/#11-httpjsonrest-protocol-binding)。

- 独立 Java HTTP 客户端在 Worker 侧运行，先读取已登记本地 origin 的 AgentCard，再检查预登记 Agent/Capability/Version/Skill 映射、Card 版本、接口 URL、HTTP+JSON 绑定、协议版本及媒体类型。不会使用未登记的 Card URL 或重定向；文本媒体类型不是业务 schema，另用确定性 fixture 输入/输出校验。
- 实际 HTTP 调用 `POST /message:send`，使用 A2A 1.0 消息外形。Agent A 先返回 WORKING Task，随后同一 ID 的 `GET /tasks/{id}` 读取 COMPLETED 和 Artifact；Agent B 直接返回 ROLE_AGENT Message。Task / Message 两种结果均转换为本平台的合成结果。
- `cp_a2a_interaction` 保存来源 Agent、endpoint、tenant、skill、capability version、card SHA-256、发送 messageId、对端 Task/contextId（直接 Message 的 remoteTaskId 为空）。本地 ControlTask ID 与远端 Task ID 各自独立；对端 Task 唯一域为 tenant+Agent+endpoint+remoteTaskId。
- 错误 Skill、协议版本在发送前拒绝；错误 GetTask identity/context 或非完成状态不产生本地结果。Worker 只返回经过适配校验的报告，Control Plane 不进行外部调用。报告与完成事件同事务写入，变化回执不等价于原事件重放。
- **未宣称完整 A2A conformance**：自写最小 outbound adapter + 两个独立 loopback HTTP fixture（不是官方 SDK/第三方 Agent 的互操作测试）；TLS、认证与委派、通用错误处理、远程 Task 未知结果对账、耐久的 Send 前 correlation/outbox、持续轮询/订阅、cancel、入站 facade、推送、扩展均待后续。客户端单次 Send，当结果未知时返回错误，不自动重发。真实环境不得凭 Worker 自报 Card digest 代替注册中心验证及独立授权。M2 的远端交互只在完成时落表；断网发生在发送后或返回前尚未实现恢复。固定图目前没有 FAILED/cancel/rebind 生命周期，过期 attempt 留待 M3。

## 数据与验收依据

新增表为 `cp_graph`、`cp_graph_node`、`cp_graph_edge`、`cp_graph_input`、`cp_a2a_interaction`。M1 Task/Attempt/Artifact/Event/Inbox 继续使用；不引入第二套 Task 状态机或 Graph DB。所有 SQL 在独立 PostgreSQL 实例运行，不是生产迁移。

接口：[M2 OpenAPI](../api/m2.openapi.yaml)，[原 M1 OpenAPI](../api/m1.openapi.yaml)。

验证：2026-12-29，Java 25.0.5.1、Spring Boot 4.2.0、Maven 3.9.12、独立真实 PostgreSQL 14.25。执行 `mvn -B test`（本次本地离线缓存）。**8 tests, 0 failures, 0 errors, 0 skipped，BUILD SUCCESS**。

| 验收 | 可观察断言 |
|---|---|
| M2 fan-out / join + A2A | 四节点、四条依赖、四个 Attempt、两条远端交互；错误 Skill/版本不发送；Task + Message 真实 HTTP；单分支完成不释放 combine；仅 Root Inbox；重复回执/变更关联拒绝；m1 Worker 无法误领 |
| M2 并发 | 四次并发提交仅一个 Root/Graph；两个 sibling 同时提交仅一个 combine；错误远端 context 拒绝 |
| M2 重启 | Spring ApplicationContext/HTTP 服务重启、同一个 PG 库；一条已记录 A2A fixture receipt 重放不重复，另一条完成后仅释放一个 combine；最终一个 Root Inbox |
| M1 回归 | 原 5 个 Task/Worker/权限/幂等/服务重启测试全部通过 |

M2 重启测试使用合成远端回执隔离控制面的恢复能力；真实 HTTP 对端调用在独立测试中验证。未进行 JVM/DB 崩溃注入或第三方 SDK conformance；没有模型调用或外部业务系统写入。
