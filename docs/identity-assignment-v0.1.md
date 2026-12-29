# 01｜Identity & Assignment 评审草案

状态：核心原则已确认（2026-12-29），接口候选与验收待细化，对应 [控制面 v0.1](control-plane-v0.1.md) 第 2、3 节。本次只定义身份、归属和生命周期边界；授权规则与 Capability 解析在后续模块评审。

## ADR-01：Agent Definition、身份、组织归属、执行实例分离

```mermaid
erDiagram
    PRINCIPAL ||--o| AGENT_IDENTITY : subtype
    AGENT_DEFINITION_VERSION ||--o{ AGENT_IDENTITY : bound_to
    AGENT_IDENTITY ||--o{ ASSIGNMENT : has
    ORG_SUBJECT_REF ||--o{ ASSIGNMENT : references
    AGENT_IDENTITY ||--o{ RUNTIME_INSTANCE : executes_as
    RUNTIME_INSTANCE }o--|| WORKER : hosted_by
```

| 对象 | 回答的问题 | 关键字段 |
|---|---|---|
| Principal | 谁是可认证、可审计的行为主体？ | tenantId, principalId, type(HUMAN/AGENT/SERVICE), status, revision |
| AgentDefinitionVersion | 这个 Agent 被定义成什么？ | definitionId, version, runtimeProfileRef, status |
| AgentIdentity | 具体是哪一个 Agent？ | agentId, principalId, definitionId, definitionVersion, lifecycleStatus |
| Assignment | 这个 Agent 在企业里归属谁、关联哪些职责？ | assignmentId, agentId, subjectRef(type/id/source), relationType, validFrom, validUntil, status, revision |
| RuntimeInstance | 此刻由哪一实例执行？ | instanceId, agentId, workerId, sessionRef（运行时资源） |

AgentIdentity 是类型为 AGENT 的 Principal 的扩展；两者通过稳定的一对一关联解析。定义支持多身份实例化；定义版本变更需要显式发布/切换，旧任务可追溯当时绑定版本。不把 Worker、Pod、Session、登录设备、认证密钥当作 Agent 身份。一个身份可拥有多个运行实例；权限与实例位置解耦。

### Assignment 不是 Authority

组织主数据仍由 HR/组织系统维护，平台只引用受信任来源内的稳定 ID（Employee、Position、Department、Project）。Assignment 是关系和有效期，而非复制员工表。

建议区分三种关系：

- OWNED_BY：管理归属、维护责任；不代表被管理者的业务权限。
- REPRESENTS：Agent 以谁为代表执行的候选关系；实际代表执行仍需有效委派与当前策略许可。
- MEMBER_OF：岗位/部门/项目等组织成员关系；不自动继承部门全部权限。

业务权限由 Delegation & Policy 决定，例如实际 actor 为 Agent、representedSubject 为员工时，审计保留两者，且员工身份不能从 Agent 的请求体任意指定。Assignment 可作为策略输入，不是访问令牌，也不是权限全集。

## 两种实例化方案

| 方案 | 优点 | 限制 |
|---|---|---|
| 固定每员工一个 Agent Identity | 用户体验简单，默认私有上下文清晰 | 多角色、岗位变化、代理交接需额外建模 |
| Identity 与 Assignment 独立（推荐） | 同一身份可关联多组织关系，多角色与生命周期可表达 | 单次请求必须显式确定有效授权上下文，避免隐式权限并集 |

推荐数据模型不强制一人一 Agent；产品第一版仍可配置“一位员工一个默认 Employee Agent”。组织 Agent 可独立归属于部门/项目；员工私有 Session / Memory 不因为组织 Assignment 而自动共享。已有多个有效 Assignment 时，不能按多个岗位权限取并集；调用方必须明确或由可信配置确定本次身份上下文，并由 PDP 判定。

## 候选接口

| 接口 | 约束 |
|---|---|
| GET /v1/principals/{principalId} | 已认证主体只读经授权可见身份投影；身份来源由可信绑定解析 |
| POST /v1/agent-definitions | 新建定义与初始版本；定义管理权限 |
| GET /v1/agent-definitions/{definitionId} | 返回定义元数据及经授权版本引用 |
| POST /v1/agent-definitions/{definitionId}/versions | 创建新的不可变版本，不静默替换旧版本 |
| POST /v1/agents | 以已发布定义版本生成 AgentIdentity/Principal 关联；不创建 Worker |
| GET /v1/agents/{agentId} | 查询稳定身份、生命周期、定义版本和可见关联 |
| POST /v1/agents/{agentId}/assignments | 受信任组织主体引用、relationType、有效期；幂等提交 |
| GET /v1/agents/{agentId}/assignments | 按有效期、状态和读取权限查询 |
| POST /v1/assignments/{assignmentId}:revoke | 记录撤销事实、原因与时间，保留历史；供执行点重新授权 |
| POST /v1/agents/{agentId}:suspend | 停止该身份新授权/新任务；在途动作需根据策略阻断或对账 |
| POST /v1/agents/{agentId}:resume | 经授权恢复身份；不隐式恢复已失效 Assignment、Delegation 或旧 Lease |

以上为 v0.1 评审候选。身份模型不负责登录协议或发放密钥；认证适配器将外部已认证凭证绑定到 tenantId/principalId。请求中的 actor 声明只用于核对，不被当作可信身份。

### 示例：建立一个归属关系

```http
POST /v1/agents/agent-01/assignments
Idempotency-Key: assign-01
```

```json
{
  "subjectRef": {"source": "org-master", "type": "POSITION", "id": "position-01"},
  "relationType": "MEMBER_OF",
  "validFrom": "2027-01-01T00:00:00Z",
  "validUntil": null
}
```

有效授权的管理主体创建关系；tenantId 与 issuer 由认证上下文生成，不从正文信任。重复提交返回同一 assignmentId；同键更改组织引用或有效期返回冲突。缺失或不可验证的组织主体、跨租户引用、越权管理均拒绝。暂无必要确定数据库或语言。

## 生命周期与验收

- Identity：ACTIVE / SUSPENDED / RETIRED。状态迁移审计记录，不删除历史行为主体。Retire 不代表删除历史任务。
- Assignment：PENDING（尚未生效） / ACTIVE / EXPIRED / REVOKED。时间与撤销由控制面判定，不能只依赖缓存。未来生效的 Assignment 不授予当前代表关系。
- 旧任务记录原身份、定义版本、Assignment 引用；每次需授权的新动作仍校验当前状态。组织关系变化产生失效事件，执行点重新判定；不盲目宣称既发生的外部写入能撤销。

| 验收 | 预期 |
|---|---|
| 同一个 Agent 在两个 Worker 上启动 | 稳定 agentId/principalId 不变，instanceId 不同；权限不增加 |
| 同一 Agent 具有两个岗位 Assignment | 明确本次上下文，不默认并集；无对应授权的动作被拒绝 |
| 撤销关系或暂停身份后恢复旧 Task | 当前授权不再满足时拒绝新的副作用；历史查询按读取权限保留 |
| 创建新的定义版本并切换身份绑定 | 新任务使用选择版本；旧 Task 保留原版本证据，不静默换行为 |
| 跨租户伪造或更改 claimed actor | 不能访问或代用其他主体；记录拒绝且不泄露对方数据 |

均为待验证契约；未实现或运行真实测试。

## 已确认的核心决策（2026-12-29）

1. 企业的 Agent Identity 相比 Employee 是否独立：建议独立，但产品默认使用一人一 Employee Agent。
2. Assignment 是否仅描述组织归属和代表关系，不直接赋予权限：建议是，实际委派/权限在下一模块判定。
3. Runtime 实例是否与身份分离：建议是；不同 Worker、Session 或 Workspace 不构成新的业务身份。

上述 1–3 项原则已确认；其余接口仍为草案。下一步评审 Capability & Registry，不先选业务域。
