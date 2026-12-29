# M17：控制面统一审计与链路可观测性

## 1. 目标与架构决策

沿用 M1–M16 的事实源，不复制一份可能与实际执行脱节的全局流水账。
Task 是控制面的关联主键，A2A Task/Context、Attempt、Session、Workspace、Approval
以及外部效果凭证保留各自身份和生命周期。仅查询已提交事实，观察不得成为新的
执行授权，也不能通过审计接口读取 Worker 私有上下文。

```mermaid
flowchart LR
  A["Agent / Task owner"] --> P["Identity + policy"]
  P --> Q["GET /v1/tasks/{taskId}/trace"]
  Q --> S["PostgreSQL read-only<br/>REPEATABLE READ snapshot"]
  S --> T["Task + TaskEvent<br/>Graph / Plan revision / Input"]
  S --> M["Inbound A2A + outbound<br/>journal / observations"]
  S --> W["Attempt + binding<br/>Session / checkpoint metadata"]
  S --> R["Workspace grant / promotion<br/>delegation / GC receipt"]
  S --> G["Approval + governed action<br/>action audit / target receipt"]
  S --> L["Lifecycle finding / termination<br/>Task artifact / Inbox"]
```

不在当前 PoC 中将 Trace ID 冒充 OpenTelemetry span ID：当前接口是业务控制面 trace，
不是网络 span、模型 token 追踪或分布式时钟的实现。

## 2. 接口及边界

新增 [OpenAPI M17](../api/m17.openapi.yaml) 的 `GET /v1/tasks/{taskId}/trace`。
使用现有 fixture Bearer 登录，不接受由请求方传入的 tenant/caller、表名、任意查询条件。

- `TASK`：独立 Task；`GRAPH_ROOT`：root 与同租户、同 caller 的已物化节点
  （含退役节点）、依赖、输入产物版本、计划修订历史；`GRAPH_CHILD`：仅该 child 自身及
  所属 root/graph 的索引，不自动展开兄弟节点。无 Task 的候选节点仍可在 root graph 中看到。
- 先验证请求 Task 的 tenant/caller，再从该权限范围提取关联 Task ID。
  每个来源表按 Task ID 或其外键关联；graph 输入及 plan 修订再核对原事实所有者。
  Workspace 相同不意味着 Task 所有权相同，Worker 身份也不是 Agent 身份。
  撤权后 Task 所有者可查看已发生的授权引用和版本事实，但不能借 Trace 读取已撤权文件；
  仅 Workspace 所有者无权查看另一 Agent 的 Task。
- 23 个具名 section，始终存在；无事实返回空数组。明确列白名单，**不返回**业务输入
  及结果正文、提示词或 native checkpoint 字节、模型输出、暂存内容、Workspace 文件路径、
  请求/响应 payload、远端 endpoint、内容摘要/指纹（保留公开 Agent Card digest）。
  不读取 Workspace 全局文件历史或其他 Session，且不读取共有 delegation 全量审计记录。
- HTTP 401 未登录；403 类型/策略拒绝；404 不可见（与不存在相同）。
  任何 section 超过 1000 行或 root 超过 100 个已物化 Task，返回 409，不返回看起来完整的
  部分 trace。PoC 限额不是生产分页或速率限制。Graph 关联范围异常同样拒绝。

## 3. 事实与证据的关联

| 事实 | 关联维度与语义 |
|---|---|
| tasks / taskEvents | Task 状态、revision、实际接受事件及其时间 |
| graphNodes / graphEdges / graphRevisions / graphInputs | 节点生效/退役 revision、Planner kind、源产物 ID/version |
| agentMessages / remoteDispatches / remoteObservations / remoteInteractions | 入站 A2A Task/Context ID；出站 permit、send、get 观察 revision、远端 ID 与当前 journal 状态 |
| attempts / runtimeReceipts / workerBindings | attempt ID、lease epoch、Worker registration generation、recovery mode 与前序 attempt、被采用的 checkpoint ID |
| sessions / checkpoints | logical Session / Workspace ID、绑定版本、native 格式及字节数，不包含 native 内容 |
| workspaceDelegations / workspaceGrants / workspacePromotions / stageGcReceipts | 此 Task 的授权引用、固定 snapshot/base revision、提交版本、撤权时间、暂存 GC 收据；不查询共享工作区当前全局 head |
| governedActions / approvals / governanceAudit / targetReceipts | Action 专属审批与审计、权限 epoch、独立 target ledger 的版本/凭证；不把共享 delegation 的其他 Action 暴露给调用者 |
| lifecycleFindings / terminations | M16 最新发现及解决状态、M15 终止理由与 fence 收据 |
| taskArtifacts / inboxDeliveries | Task 结果 ID 及独立 Inbox ACK 状态；不是 Workspace 文件提交 |

`@Transactional(readOnly=true,isolation=REPEATABLE_READ)` 覆盖首次 scope 检查及全部
查询。避免先读旧 Task revision 再读到新完成凭证；接口不会申请 lease、产生日志事件、
ACK Inbox 或触发重试/恢复。每个 section 有稳定排序；只在实际存在相应时间列时返回时间。
某些事实是当前投影（Attempt 状态、Inbox ACK、M16 最新 finding），不伪造历史状态转移或统一时间线。
ROOT 与 child 的 event revision 都是 Task 局部版本，不能跨 Task 按 revision 作全局排序。

## 4. 运行验收

在 M16 同一代码基线与合成数据库上运行：

```bash
cd dsh-worker && npm ci --ignore-scripts && npm test
cd ..
mvn -Pembabel,agentscope,dsh test
```

M17 新增与扩展的集成验证：

1. 独立 HTTP Trace：未认证/Worker/拒绝身份/其他 Agent/同 principal 不同 tenant 拒绝；
   完成并发期间 Task revision 与末尾真实事件一致，结果/Inbox/runtime receipt 要么全部出现，
   要么都不出现；重复读取稳定且不 ACK，随后显式 ACK 仅改变 Inbox 状态。
2. 上限 1001 条合成事件记录：拒绝且不返回部分历史，不修改数据。
3. M8 真实 loopback 入站及出站 A2A diamond：root 有完整图、4 个执行节点与一个 root Inbox；
   child 不展开兄弟节点，协议 ID 和控制面 ID 有明确映射；M6 重规划 trace 保留旧节点与两个计划 revision。
4. M14 实际共享 Workspace：不同 Session、明确委派版本、已发布版本 v3 可追溯；撤权后
   Delegate 只可读自身历史事实，不能读 owner Task、owner 私有文件/Grant 或正文，owner 也不能读 delegate Task。
5. M12 真实 AgentScope native checkpoint 和跨 JVM/Control Plane 重启：trace 关联旧、新 attempt
   和恢复 checkpoint，native 历史 marker 与 base64 均不得出现。
6. M3 真实 target 独立事务收据和丢确认对账：trace 保留 OutcomeUnknown、TargetConfirmed、
   审批及同一 receipt，禁止关联共有委派的无关审计。
7. M15/M16：回收前后的实际 lease finding、终止收据、staging GC tombstone 可追溯，
   已发布及其他任务暂存不被混入；自动巡检和 GC 跨 CP 重启后仍可查询。

**实际结果（2026-12-29）**：JDK 25.0.5.1、Maven 3.9.12、Spring Boot 4.2.0、
嵌入式 PostgreSQL 14.25、Node 24.24.0；全量 Java 87 组、Node 4 组通过（失败、错误、
跳过均为 0）。新增 2 组测试并扩展 8 个既有集成验收路径；无真实模型服务调用、无业务数据写入。
OpenAPI 58 paths / 83 schemas，所有本地 schema 引用均存在。

## 5. 生产化留项

此接口是现有控制面证据的只读聚合，不是合规不可篡改账本；未将所有拒绝调用、
Worker heartbeat 历史、模型/provider 内部事件转成持久事件。M3 Action 专属审计仍保留。
没有实现外部日志/SIEM、OTel collector、跨服务 span 传播、审计管理员 RBAC、分页、
大规模索引压测、数据保留策略或生产身份。数据库一致性是一个 PostgreSQL 实例内的保证，
不代表外部系统强一致或 exactly-once。本轮继续使用项目原有嵌入式 PostgreSQL 测试基线；
正式试点前应验证仍受支持的 PostgreSQL 版本、迁移与权限策略、全链路负载和故障恢复。
