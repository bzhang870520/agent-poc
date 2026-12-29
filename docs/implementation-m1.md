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

## 当前验证状态

Java 25 已编译通过独立领域类型与 PlannerPort；Python Worker 脚本语法检查通过；OpenAPI YAML 可解析、内部 schema 引用完整（未进行完整规范一致性校验）。完整 Spring Boot 编译与 PostgreSQL HTTP 集成测试正在执行/待确认，不能将预期测试场景视为已通过。
