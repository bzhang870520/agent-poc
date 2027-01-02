# 02｜Capability & Registry 评审草案

状态：核心原则已确认（2026-12-29），接口候选与验收待细化。前置原则见 [Identity & Assignment](identity-assignment-v0.1.md)，总览见 [控制面 v0.1](control-plane-v0.1.md)。

## ADR-02：能力是契约，Agent 是能力提供者，Registry 是发现与解析机制

```mermaid
flowchart LR
  CD[Capability Definition] --> CV[Capability Version]
  CV --> CB[Capability Binding]
  AI[Agent Identity] --> CB
  CB --> EP[Execution Entry Ref]
  REG[Registration Store] --> ING[Ingestion / Validation]
  ING --> DP[Discovery Projection]
  CV --> DP
  CB --> DP
  DP --> RES[Capability Resolver]
  RES --> P[Policy Decision]
  P --> G[Message Gateway / Scheduler]
```

**关键区别**：Capability 描述“能做什么”；AgentIdentity 描述“谁提供它”；Binding 描述“通过哪个版本化入口实现它”；Registry 提供经验证、可搜索的视图与解析证据。Worker/Pod 不是 Capability 的身份。

### 1. 核心对象

| 对象 | 关键字段 | 归属 |
|---|---|---|
| Capability | capabilityId, semanticKey, name, description, ownerRef, lifecycleStatus | 能力目录 |
| CapabilityVersion | capabilityId + version, inputSchemaRef, outputSchemaRef, requiredActions, compatibility, completionSemantics | 不可变的语义及输入输出契约 |
| CapabilityBinding | bindingId + revision, capabilityId/version, providerPrincipalId, entryKind, executionRef, runtimeProfileRef, availability | 能力的具体提供者和执行入口 |
| Registration | registrationId, ownerPrincipalId, sourceType/ref, registeredEndpointRef, declaredMetadata, status | 注册管理 |
| DiscoveryProjection | discoveryId, bindingId/revision, observedAt, staleAt, trustStatus, healthStatus, registryRevision | 消费者只读投影 |
| ResolutionEvidence | resolutionEvidenceId, normalizedRequestHash, capabilityVersion, bindingId/revision, registryRevision, policyInputHash, decisionRef, resolvedAt, expiry | 本次解析及决策的可追溯记录 |

关系：一个 Capability 可有多个版本；同一版本允许多个 provider binding；一个 Agent 可提供多个 Capability。注册/发现不把 Provider、Capability 及具体运行实例强行合成一个对象。

### 2. Capability 不是 Tool，也不是协议

同一 Capability 可以被以下方式实现：

- AGENT：通过 Agent Message Gateway 交给另一个有身份的 Agent（A2A 等适配）。
- WORKFLOW：通过受控工作流入口执行。
- TOOL：通过经过暴露和授权的类型化原子工具执行；不要求该工具具备 Agent Loop。
- 其他 entryKind 可经契约扩展。

Worker/Harness 的选择属于 Runtime Scheduler。Binding 只提供版本化入口与运行要求，不直接写死 Pod、机器、临时 IP 或具体 Session。

```json
{
  "capabilityId": "cap.validate-artifact",
  "version": "1.0.0",
  "inputSchemaRef": "schema://validate-artifact/input@1",
  "outputSchemaRef": "schema://validate-artifact/output@1",
  "requiredActions": ["artifact.read", "validation.record"],
  "completionSemantics": "RESULT_ARTIFACT"
}
```

```json
{
  "bindingId": "binding-01",
  "revision": 1,
  "capabilityId": "cap.validate-artifact",
  "capabilityVersion": "1.0.0",
  "providerPrincipalId": "agent-01",
  "entryKind": "AGENT",
  "executionRef": "agent://agent-01/capability/validate-artifact",
  "runtimeProfileRef": "profile://agent-runtime@1"
}
```

这里的 requiredActions 只是候选策略输入，不是授权声明。工具、Agent Card 的 skill、MCP Tool Spec 都需映射并校验后才能成为企业能力绑定；其来源声明不能直接授予访问权限。

### 3. 注册、摄取、发现与解析分层

| 层 | 责任 |
|---|---|
| Registration | 可写；受信任管理主体登记来源、协议、端点、声明元数据；维护注册生命周期 |
| Ingestion | 校验来源身份、协议、schema、版本和来源可信度；保留不可变的观测版本 |
| Discovery | 可读投影；只返回调用者当前有权发现的资源；健康状态是可调度性证据，不是授权 |
| Resolution | 针对具体 capabilityId/version、任务输入、授权上下文产生明确的候选或无匹配，并固化证据 |

手动登记和 Agent Card 自动摄取共享上述语义边界。自动来源可以拥有自己的 registrationSourceRef，而不必要求人工创建 Service。不要把未验证的远端 Card 直接当作受信任企业身份；也不要将发现端点用于绕过 Message Gateway、Policy 或 Worker Gateway。

### 4. 解析顺序：不要把 Registry 变成另一个 LLM

```mermaid
sequenceDiagram
  participant A as Organization Agent
  participant R as Registry Resolver
  participant P as Policy Decision
  participant G as Gateway / Scheduler
  A->>R: capabilityId + version constraint + task context
  R->>R: verified candidates + compatibility + freshness
  R->>P: caller + delegation + candidate/action scope
  P-->>R: allow/deny + decision ref
  R-->>A: eligible candidates + resolution evidence
  A->>G: choose approved provider/entry
  G->>P: enforce current authorization before execution
```

业务层的目标理解与规划归 Agent。Registry 对显式 capabilityId、版本、可用性、受信任上下文做确定性解析，不让 LLM 决定权限，也不让 Gateway 因路由而扩大权限。多个满足条件的业务提供者由组织 Agent/明确路由策略选择；Scheduler 再确定哪类 Worker 与具体执行实例。已指定目标 AgentIdentity 时不再随机重新发现其他 Agent；当前目标不可用时输出明确失败/待调度，而不是静默切换。

### 5. 最小 API（候选）

| 接口 | 语义 |
|---|---|
| POST /v1/capabilities | 新建语义定义及初始版本（管理权限） |
| GET /v1/capabilities/{id} | 授权后的定义与版本元数据 |
| POST /v1/capabilities/{id}/versions | 创建不可变新版本；已有 Task 保留旧版本引用 |
| POST /v1/agents/{agentId}/capability-bindings | 为已验证提供者注册版本化绑定 |
| GET /v1/agents/{agentId}/capabilities | 查询可见能力绑定 |
| POST /v1/capability-bindings/{id}:disable | 停止新解析，保留历史按权限访问 |
| POST /v1/registry/services | 人工登记可信来源（可选入口） |
| PATCH /v1/registry/services/{id} | 基于 revision 更新注册元数据 |
| POST /v1/registry/services/{id}:ingest-agent-card | 验证并摄取外部元数据；不能直接提升权限 |
| POST /v1/registry/services/{id}:disable | 禁止新解析；触发投影失效 |
| GET /v1/discovery/agents | 按可见范围、协议、状态与分页发现 Agent |
| GET /v1/discovery/capabilities | 按能力、兼容版本、提供者等过滤 |
| POST /v1/discovery:resolve-capability | 规范化解析条件，返回关联 evidenceId 与兼容候选；与 /internal/registry:resolve-capability 共用同一解析服务 |

示例解析请求（认证主体来自已验证上下文）：

```json
{
  "capabilityId": "cap.validate-artifact",
  "versionConstraint": "1.0.0",
  "taskId": "task-01",
  "inputArtifactRefs": ["artifact://input-01@v1"],
  "delegationId": "delegation-01"
}
```

响应候选引用至少带 capabilityVersion、bindingId/revision、providerPrincipalId、entryKind、executionRef、registryRevision、sourceRef、observedAt、staleAt、resolutionEvidenceId。拒绝时返回不泄露未授权主体或能力存在性的稳定领域原因。客户端查询到候选不获得执行权限；真实调用时由 PEP 对当前 Policy 重新判定。

### 6. 生命周期与兼容

- 定义版本发布后语义/输入输出不原地变更；新增版本并声明兼容关系，不能仅比较版本字符串断言兼容。
- 绑定 revision 更新、注册禁用、发现投影过期应明确传播；禁止用陈旧投影选中新执行入口。紧急撤权由执行点即时校验，不能等待索引刷新。
- 在途 Attempt 绑定确定版本及 provider identity。确需切换入口，明确 rebind/replan；检验输入、审批依据及权限兼容，并用新的 Lease 代际拒绝迟到回执。
- 注册/投影删除或禁用不级联删除 Task、Artifact、审计；历史按当前读取权限保留。

### 7. 验收契约（待验证）

| 场景 | 预期 |
|---|---|
| 两个 Agent 提供同一 Capability 版本 | 两个独立 Binding；可明确选择提供者；不创建两个 Task |
| 一个 Agent 提供多个能力 | 可独立管理能力契约；禁用一个绑定不撤销其他能力 |
| Agent Card 自声明更高权限 | 无法获得授权；未验证或不兼容数据不得进入可用投影 |
| Discovery 可见但执行不获授权 | PEP 拒绝，即使已取得 endpoint/evidenceId |
| 绑定被禁用、端点变更或投影已过期 | 新解析拒绝旧绑定；历史读取仍受授权；在途不静默改路由 |
| 无匹配版本或不可用 Worker | 明确区分能力不可匹配与执行资源不足；记录解析证据 |
| 调度从 Worker A 改为 Worker B | 同一身份与能力版本，权限不增加；旧 Attempt/Lease 不能推进新状态 |

未运行真实实现测试。建议选择一个完全合成 Capability 先验证正向与负向路径，无须确定业务领域。

## 已确认的三个原则（2026-12-29）

1. Capability 定义与提供者、实际执行入口分离；一个能力可由多个 Agent 或非 Agent 执行入口提供。
2. Registry 拆成注册、摄取、发现、解析证据；发现不等于执行授权。
3. Capability Resolver 做确定性匹配，Organizational Agent 做业务选择，Runtime Scheduler 做实例调度。三者不应成为一个服务的职责混杂。

以上三个原则已确认；进入 Delegation & Policy 模块。未决定 Capability 的业务粒度、版本策略细节与选择权优先级。

参考：[A2A 1.0](https://a2a-protocol.org/v1.0.0/specification/) 与 [Google Agent Registry 数据模型](https://docs.cloud.google.com/agent-registry/data-model)，仅作为协议映射与注册/发现分层参考。
