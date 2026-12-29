# ADR-06｜控制面 PoC 技术栈选择

状态：提议，待确认。核对日期：2026-12-29。适用范围仅为控制面与合成 Worker/Agent 测试替身，参考 [最小 PoC 范围](integration-review-poc-v0.1.md)。

## 决策建议：Go + PostgreSQL，业务协议按 A2A 1.0 适配

我们正在实现的是确定性的企业 Agent 控制面，而不是 Multi-Agent 推理框架。核心负载是接口、身份权限判定、任务图版本、持久状态机、并发 Worker/Lease、事件和跨协议投递。LLM 调用、Session/Memory、插件组合及 Agent Loop 属于可替换执行面。语言选择应以任务/权限契约可靠性、团队维护与测试成本为主。

| 维度 | Go | Java |
|---|---|---|
| Gateway、调度与并发 I/O | 标准库、context 与 goroutine 便于小型独立服务、执行连接和明确的取消语义 | 也可依靠成熟并发/HTTP 框架实现；适合已有 JVM 平台 |
| 事务与状态机 | 显式事务、类型和接口，便于观察持久受理、outbox 和 revision 边界 | Spring 事务管理、企业数据集成成熟；需明确异步与事务传播边界 |
| A2A 1.0 | [官方 Go SDK](https://github.com/a2aproject/a2a-go)，当前 v2.9.0 | [官方 Java SDK](https://github.com/a2aproject/a2a-java)，当前 v1.6.0.Final |
| 企业 IAM/BPM/ERP | 可通过 HTTP/gRPC、标准身份和独立适配器对接 | 有较丰富的 JVM 企业集成生态；如果现有组织基础采用 Java，优势明显 |
| Harness 生态 | 控制面不需在同语言运行；DSH、Codex、AgentScope、ADK 可通过 Worker/Gateway 接入 | 便于直接嵌入 ADK Java、AgentScope Java，但本项目没有要求嵌入 |
| PoC 取舍 | 推荐：小而可独立部署的控制面，显式领域状态机，不依赖大型应用框架 | 备选：若将来团队、IAM/事务集成或 JVM SDK 复用成为主约束，应重新评估 |

本比较不是性能压测，也不声称 Java 无法胜任高并发。Go SDK 与 Java SDK 的版本都不是 A2A 协议版本；先验证实际 binding 和安全/任务语义，不因 SDK 声称支持而承诺 conformance。

## 组件建议

| 组件 | 候选实现 |
|---|---|
| 控制面主进程 | Go 1.27 系列，起始环境支持时使用 [1.27.5](https://go.dev/doc/devel/release#go1.27.0)，版本固定后运行测试；标准 net/http、类型化领域接口 |
| Durable Store | PostgreSQL（建议受支持的 18.x，实际部署前固定补丁版本），显式 SQL 事务、唯一键/条件更新及 outbox |
| 文档与北/南向 API | OpenAPI 3.1 契约；先实现最小端点与确定性模拟 Worker |
| A2A | [a2a-go v2.9.0](https://github.com/a2aproject/a2a-go/releases/tag/v2.9.0)，通过 adapter 接入；先 HTTP+JSON 一种 binding，使用实际协议 fixture 测试 |
| Worker | 独立进程模拟 Tool Worker / A2A Agent；真实 DSH、ADK/AgentScope、Codex 等后续通过 adapter 接入 |
| 事件与传输 | 事务化 outbox + 调度消费去重，HTTP/SSE 观察及主动 Worker 拉取；本阶段不引入 Kafka/Redis/额外消息中间件 |
| 权限 | 独立 PDP/PEP 接口 + 确定性合成规则，实际身份系统与策略引擎留接口，合成凭证不得用于生产 |
| 验收 | go test、并发竞态检查、真实 PostgreSQL 事务/重启、HTTP 端到端测试；按 [P01–P08](integration-review-poc-v0.1.md#3-poc-验收门槛未运行) 分阶段 |

PostgreSQL 的 [事务隔离](https://www.postgresql.org/docs/current/transaction-iso.html) 与 Go 的 [事务接口](https://go.dev/doc/database/execute-transactions) 为实现提供基础机制；正确性仍取决于受理记录/任务/outbox 同事务写入、并发约束、状态更新前置条件及序列化失败处理。MVP 可用独立合成目标 ledger 模拟外部写回，不能把该 ledger 的事务能力泛化为所有外部系统具备相同保证。

## 拓扑与代码包边界（候选）

```text
cmd/controlplane / cmd/worker-fixture
internal/domain/{identity, capability, policy, task, graph, approval, worker, event}
internal/application/{admission, resolution, scheduling, reconciliation}
internal/ports/{store, worker, gateway, policy}
internal/adapters/{postgres, http, a2a, workerfixture}
api/openapi
migrations
tests/integration
```

模块化单体先保持领域契约清晰，只有 Worker 测试替身/外部 A2A 测试服务分进程。具体目录与依赖固定方式随 M0 接口规范细化，不先写大量模板代码。Task 状态仅有一个权威实现，A2A SDK 的 TaskStore/事件队列应适配协议映射，不能另立企业任务事实源。

## 为什么现在不选其他方案

- **全 TypeScript**：可复用 DSH/Cordis 源码，但我们尚不需在控制面嵌入其插件内核；会话和模型运行时不是本阶段核心。
- **全 Java**：适合已有 Java 企业团队，仍是合理备选。当前以独立 Gateway、持久调度、语言无关 Worker 边界为主，不因 AgentScope/ADK Java 存在而强制所有平面用 Java。
- **直接采用某个 Harness 做控制面**：无法仅凭其当前 Session、Workflow、插件或 Worker 抽象证明稳定满足人-Agent 组织关系、跨 Harness TaskGraph、显式委派及独立业务回执的企业契约。
- **先上 Kafka/K8s/微服务**：增加运维与一致性边界，无法替代最小受理与恢复验收；实际规模、故障隔离和独立部署需求明确后再评估。

## 立即下一步

确认 Go + PostgreSQL 后，先在独立实现分支编写 M0/M1 的接口、最小事务存储和单节点测试，不在当前文档 PR 中堆叠代码。保留 TaskGraph 模型，后续 M2 加入真实 A2A binding 与四节点图、M3 验证故障与治理。当前未安装依赖、运行代码、部署服务或合并 main。
