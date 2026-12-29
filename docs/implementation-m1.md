# Java 控制面 M0/M1 · 实现说明

仅业务无关的第一条纵向链路；代码为实验用途。沿用 [总览](control-plane-v0.1.md)、[PoC 评审](integration-review-poc-v0.1.md) 和 [技术栈 ADR](adr-06-tech-stack.md)。

## 已实现的契约

- 独立合成调用者/Worker/拒绝主体，认证从请求头解析，不信任正文中的 actor；只允许实验数据。
- 固定合成 Capability `cap.validate-artifact@1.0.0` 的解析和当前受理/执行规则；真实 Registry/Delegation 尚未接入。
- PostgreSQL 持久 Task + 原始提交键及 intent hash + dispatch outbox + 事实事件原子提交；并发相同请求返回同一任务。
- 独立 Worker 经 HTTP Claim，持久化 Attempt 与 Lease，旧代际/过期 Lease 无法推进状态。
- 模拟 Worker 返回类型化合成结果并经控制面校验；Artifact、完成记录、逻辑 Inbox 独立可查询，ACK 不改变 Task 状态。
- PlannerPort 仅定义 GoalSpec/ContextSnapshot/ActionSpec/PlanProposal 扩展接口；本阶段不调用 LLM 或 Embabel。
- [当前 API](../api/m1.openapi.yaml) 为 M1 实际范围，不宣称整个 v0.1 已完成。

## 本地运行

要求 JDK 25、Maven、独立 PostgreSQL 测试数据库。启动前为本地 fixture 配置数据库和四个不同的临时测试 token（通过环境变量注入，不把真实凭据写进仓库）：

```sh
export POC_DB_URL='jdbc:postgresql://127.0.0.1:5432/agent_poc'
export POC_DB_USER='<local test user>'
export POC_DB_PASSWORD='<local test password>'
export POC_CALLER_TOKEN='<unique local fixture token>'
export POC_OTHER_TOKEN='<different local fixture token>'
export POC_WORKER_TOKEN='<different local fixture token>'
export POC_DENIED_TOKEN='<different local fixture token>'
mvn spring-boot:run
```

在另一个终端使用同样的环境变量创建任务并运行独立 Worker：

```sh
curl -sS -H "Authorization: Bearer $POC_CALLER_TOKEN" -H "Content-Type: application/json" \
  -d '{"requestedCapabilityId":"cap.validate-artifact","capabilityVersion":"1.0.0","inputArtifactRef":"artifact://input-01@v1","submissionKey":"demo-01"}' http://127.0.0.1:8080/v1/tasks
python3 fixtures/worker_once.py
curl -sS -H "Authorization: Bearer $POC_CALLER_TOKEN" http://127.0.0.1:8080/v1/inbox
```

`mvn test` 通过嵌入式真实 PostgreSQL 测试实例和 HTTP 端到端测试验证并发重试、拒绝与可见性隔离、Worker 重复领取/迟到事件、独立 Inbox 回传等基础路径。测试进程使用非 root 用户。

## 明确未实现

TaskGraph 并行 Join 与动态 GraphPatch、实际 A2A transport 与 Card Skill 映射、完整 Authority/Approval/PermissionEpoch、Worker 重绑定/租约续租及未知真实业务副作用对账、事件实时订阅、真实目标系统和生产身份验证均属于后续 M2/M3。M1 中租约过期只拒绝迟到完成，不自动重新调度。当前初始数据库 schema 仅用于专用测试库；不接真实业务或部署公网。


## 已验证（2026-12-29）

在独立临时工作区使用 Temurin Java 25.0.5.1、Maven 3.9.12、Spring Boot 4.2.0 与实际嵌入式 PostgreSQL 14.25，执行 `mvn -B test` 后增加回执重启用例，再执行 `mvn -B -o test`。**BUILD SUCCESS，5 tests, 0 failures, 0 errors, 0 skipped**。

| 测试 | 验证内容 |
|---|---|
| admissionIsDurableAndConcurrentRetriesHaveOneTaskAndOneOutbox | 六个并发同键受理，唯一 Task/dispatch/event；同键异输入冲突，不同主体隔离 |
| permissionNoMatchAndReadIsolation | 未认证、角色错误、拒绝策略、无匹配能力与跨主体不可见 |
| workerClaimCompletionReplayAndIndependentInboxAck | 两 Worker Claim 竞争仅一个 Attempt；错误代际、错误产物拒绝；完成回执重放去重；Artifact 和 Inbox 权限隔离；独立 ACK |
| expiredAttemptCannotAdvanceTask | 过期 Lease 的新事件不推进 Task 或写产物 |
| exactCompletionReplaySurvivesServiceRestartWithExpiredLease | 关闭 Spring 应用、启动新应用/连接池，保留同一 PostgreSQL 数据库；准确重放已提交事件返回原回执；过期新事件拒绝，Task 版本、Artifact、Inbox 数量不增加 |

Java 25 领域类型、Python fixture 语法和 OpenAPI YAML/引用基本检查亦通过。测试数据库由嵌入式 PostgreSQL 库独立启动、测试后停止；没有连接真实业务数据库。上述重启测试重建 Spring 应用上下文与 HTTP 服务，不是进程/机器崩溃或数据库故障切换；没有测试 PostgreSQL 18、真实外部副作用、TaskGraph/A2A 互操作或生产权限，待后续里程碑验证。
