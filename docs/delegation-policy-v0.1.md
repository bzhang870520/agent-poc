# 03｜Delegation & Policy 评审草案

状态：核心原则已确认（2026-12-29），接口候选与验收待细化。前置：[Identity & Assignment](identity-assignment-v0.1.md)、[Capability & Registry](capability-registry-v0.1.md)。本模块定义组织授权、Agent 委派与实际执行的治理契约，不选择 IAM/策略引擎、凭证协议或具体业务系统。

## ADR-03：授权独立于身份、归属、能力和 Runtime

```mermaid
flowchart TB
  I[Authenticated Principal / Assignment] --> C[Authorization Context]
  D[Delegation Chain] --> C
  R[Capability / Resolution Evidence] --> C
  T[Task / Requested Action / Resource] --> C
  AP[Approval Receipt if required] --> C
  C --> PDP[Policy Decision Point]
  PDP -->|decision + constraints + epoch| PEP[Policy Enforcement Point]
  PEP -->|allowed exact action| EX[Gateway / Tool Executor / Target]
  PDP --> AU[Audit]
  PEP --> AU
```

- Identity 回答“实际是谁”；Assignment 回答“归属或代表关系”；Capability 回答“能做什么”；Authority 回答“现在允许对哪些资源做哪些动作”。
- Agent 发现某项能力、选择某个 Worker、拥有 Artifact 引用、获得模型判断结果或停在批准页面，都不能替代授权。
- PDP 判定权限；PEP 在实际访问或执行边界强制执行。二者逻辑分离，可先同进程部署。模型可提出风险判断或动作建议，不是权限事实源。

## 1. 执行身份模式

| 模式 | 实际执行主体 (actor) | 表示/委派关系 | 权限来源 |
|---|---|---|---|
| AS_SELF | 经过认证的 Agent/Service Principal | 无用户代表关系 | Agent/Service 自身获准的能力范围及业务策略 |
| ON_BEHALF_OF | 经过认证的 Agent Principal | 明确 representedSubject、Assignment 与 Delegation Chain | 该主体可获准的权限 ∩ 有效委派约束 ∩ representedSubject 可委派的当前权限 ∩ 当前政策/资源约束 |

同一 Agent 可以针对不同 Task 使用不同模式，但每次实际动作必须绑定明确、可验证的模式。不能因为委派失败就自动改用权限更大的 AS_SELF，也不能用服务账号的全局权限代替员工本人权限。代表关系不等于冒用被代表者登录账号；审计必须同时记录 human/requester、actor、representedSubject（如有）及授权链来源。

注意：资源访问的实际主体与业务责任归属可以不同。例如组织 Agent 在 AS_SELF 模式下基于其专属角色处理事项，调用者仅获得与其权限匹配的结果；员工请求并不因此取得组织 Agent 全部能力。

## 2. 核心对象

| 对象 | 最小字段 | 边界 |
|---|---|---|
| AuthorityGrant | grantId, subjectPrincipalId, sourceRef, resourceScope, allowedActions, delegatableActions, constraints, validity, revision | 权限事实/外部授权来源引用；不是 Agent Card |
| Delegation | delegationId, issuerPrincipalId, delegatePrincipalId, representedSubject（可选）, parentDelegationId, capabilityRef, resourceScope, allowedActions, purpose/taskScope, constraints, validFrom/Until, status, revision | 显式转授可委派权限；不得扩大 |
| AuthorizationContext | tenantId, actorPrincipalId, executionMode, representedSubject, assignmentRef, delegationChainRefs, taskId, capabilityVersion, actionType, resourceRefs/version, payloadHash, environmentAttributes | 每次判定的规范化上下文；来源需验证 |
| PolicyDecision | decisionId, effect(ALLOW/DENY/REQUIRE_APPROVAL), reasonCodes, policyVersion, permissionEpoch, evaluatedAt, obligations, validUntil | 决策证据，不是无限期通行凭证 |
| ExecutionGrant | grantRef, decisionId, actor, target audience, task/attempt/actionId, exact action/resource, payloadHash, permissionEpoch, expiry | 可选短期、窄范围执行凭证；格式/签发机制待定 |
| ApprovalReceipt | approvalId, controlTaskId, actionId, targetRef, payloadHash, approvalBasisRefs, approverPrincipalId, decision, expiresAt | 独立的人类确认；不扩大基础权限 |

AuthorityGrant 可源自企业 IAM、资源 ACL、平台授予或其他已授权来源。平台存储规范化所需引用、版本和约束，不默认复制外部 IAM 或存储外部服务凭据。

## 3. 多 Agent 委派规则

```mermaid
flowchart LR
  H[Employee / Authority Source] -->|delegation d1| A[Employee Agent]
  A -->|delegation d2| B[Organization Agent]
  B -->|delegation d3| C[Specialist Agent]
  C --> X[Action / Resource]
```

- 每个 delegation 绑定具体 issuer 与 delegate；认证身份必须与实际命令主体匹配。只有 issuer 拥有当前可委派权限，才能继续转授；禁止仅凭转发消息构造授权链。
- 子委派作用域、动作、有效期、约束必须不超出父级授权及 issuer 本身授权。明确传播限制（是否允许再委派、最大链深度、目的、Task、次数/额度等）。不能用权限并集替代约束求交。
- 校验整条链的 tenant、连续性、方向、有效期、撤销和来源版本；拒绝环路、伪造 issuer、缺失父级、跨租户引用。跨租户协作如需支持必须另有明确的信任与授权桥接，v0.1 不默认允许。
- 任意父级撤销/到期，依赖该父级的后续新动作必须不获许可；已发生的外部写入保留审计，必要时走独立获授权的补偿，不声称自动回滚。
- 组织 Agent 若切换为 AS_SELF 完成自己的职责，那是独立授权路径，显式记录模式及结果可见范围；不是延续原员工委派的特权升级。

## 4. PDP 与多处 PEP

| 执行点 | PEP 强制检查 |
|---|---|
| Channel / Message Gateway | 调用身份、目标可见性、消息发送/读取与委派范围、返回对象及 recipient |
| Registry Resolver | 当前调用者能否发现/解析候选；禁止从发现结论推导具体动作许可 |
| Task Admission | 允许受理请求的身份、目的、能力、幂等域；受理不代表所有动作预先获准 |
| Worker Gateway | Worker/Attempt/Lease 绑定、命令来源、当前授权上下文；运行资源分配本身不扩大权限 |
| Tool Executor / MCP Access | 对每项操作校验真实参数、资源、凭证范围、当前 policy/permissionEpoch、审批状态；所有调用通道一致 |
| Artifact / Workspace Service | 对每次读写检查实际主体、资源版本与共享关系；同一 Workspace 不等于共享全部访问权限 |
| 外部目标系统 | 使用该动作被批准的主体/受限凭证，遵守目标系统自己的授权、条件写入及回执；不得依赖早先通过的 Gateway 判定 |

内置工具、自定义工具、插件、脚本和远程 MCP 都需经过相应 PEP；模型不能通过选择另一个调用通道来规避校验。若某个 Worker/工具允许不受控的外部访问，就不能宣称该体系已提供完整执行治理，应限制网络和凭据、改用受控适配器或拒绝该操作。

```mermaid
sequenceDiagram
  participant AG as Agent
  participant EX as Tool Executor / PEP
  participant PDP as Policy Decision
  participant Target as Target System
  AG->>EX: Action(taskId, actionId, payload)
  EX->>PDP: authenticated actor + current action context
  PDP-->>EX: REQUIRE_APPROVAL / DENY / ALLOW
  Note over EX,PDP: if approval required, pause; resume rechecks everything
  EX->>PDP: validate current context + approval receipt
  PDP-->>EX: exact action + permission epoch + expiry
  EX->>Target: authorized request / conditional write
  Target-->>EX: actual outcome + receipt
  EX-->>AG: result or unknown outcome
```

只对已得到 ALLOW 且义务满足的路径发送真实请求。拒绝或待审批不发起副作用。审批回执绑定具体动作、输入版本/前置条件与 payloadHash；无关规划更新不自动作废审批，但真实动作或批准依据变化需重新核验。

## 5. 撤销、有效期与并发

- Gateway 首次检查、任务受理或租约创建不代表后续执行持续获准。短期 ExecutionGrant 需绑定主体、资源、动作、Task/Attempt 和目标接收者，不可跨 Task/Worker 任意复用。
- 当前 policyVersion / permissionEpoch 由权威授权组件管理。撤销、授权状态变更产生事件，PEP 在执行前校验有效性及当前代际；禁止仅依赖长缓存。故障时对要求强授权的动作失效关闭，不以旧 ALLOW 降级放行。
- 需要“撤销与执行原子互斥”的目标端必须提供可验证的原子检查，或由受权威服务控制的执行边界序列化。仅签发短期令牌、广播失效消息或缩短 TTL 不足以声称严格即时撤销。已提交的写入保持可追溯。
- 明确权限拒绝与外部结果未知的区别；超时后先按 actionId 对账，不能因换 Worker 就重新发起业务写入。

## 6. 候选控制面接口

| 接口 | 语义 |
|---|---|
| POST /v1/delegations | 受权主体提出受限委派；验证 issuer 可委派权限及父级链 |
| GET /v1/delegations/{delegationId} | 经授权读取委派与当前状态；不返回凭据 |
| POST /v1/delegations/{delegationId}:revoke | 撤销该关系，推进受影响权限代际；审计原因 |
| POST /internal/delegations:issue | 组织服务的内部受理路径，与外部委派共享同一权威实现 |
| POST /internal/policy:check | PDP 对规范化上下文返回 effect、原因、约束、policyVersion、permissionEpoch |
| POST /internal/approvals/{id}:validate-at-execution | 校验当前动作、审批依据及审批人授权有效性 |
| POST /internal/execution-grants:issue | 可选，签发窄范围短期执行凭证；不能让调用者自行填入权限 |
| POST /internal/execution-grants:validate | PEP 检查真实动作、当前权限代际、凭证有效期与绑定 |
| POST /internal/audit:append | 记录判定、实际执行/拒绝、审批及结果证据 |

政策配置、外部 IAM 对接和决策语言待后续设计。内部接口须认证调用方及授权目的、避免任意查询他人权限细节；鉴权失败不泄漏资源存在性或授权链私人信息。

示例（完全合成；issuer 与 actor 实际来自认证上下文）：

```json
{
  "delegatePrincipalId": "agent-specialist-01",
  "parentDelegationId": "delegation-01",
  "capabilityRef": "cap.validate-artifact@1.0.0",
  "resourceScope": ["artifact://input-01@v1"],
  "allowedActions": ["artifact.read"],
  "taskScope": "task-01",
  "constraints": {"allowRedelegation": false},
  "validUntil": "2027-01-01T01:00:00Z"
}
```

返回委派 ID、版本与有效期。试图增加动作/资源、延长父级有效期、添加未授权受益人应返回明确拒绝。幂等重试不重复创建委派。

## 7. 验收场景（未运行）

| 场景 | 可观察预期 |
|---|---|
| A 获得 artifact.read，转授 B artifact.read | 有效约束下允许；B 试图添加 artifact.write 被拒绝 |
| 父级 d1 撤销后，B 或 C 已缓存旧决策 | 新的真实执行请求被拒绝（验证所使用 PEP 的强制检查）；历史仍可审计 |
| Registry 可发现但调用不在 Delegation scope | Gateway/Tool Executor 不执行；无外部写入 |
| Worker 迁移、插件换成 MCP 或工具实现替换 | 相同动作授权不扩张，所有调用通道均经过 PEP |
| 用户批准 artifact@v1，后续尝试 artifact@v2 | 旧审批不得授权新动作；实际写入次数为 0 |
| 被拒绝的 ON_BEHALF_OF 尝试改用 AS_SELF | 不得自动提升；独立授权路径必须明确、审计、受政策控制 |
| PDP 不可用，执行方尝试使用过期 Grant | 对受控动作失效关闭，不产生副作用 |
| 两个不同主体调用相同 actionId 或伪造 representedSubject | 作用域隔离，无法借用对方授权，审计实际 actor |

## 已确认的三个原则（2026-12-29）

1. 明确 AS_SELF 与 ON_BEHALF_OF 两种执行身份模式；组织 Agent 有自己的身份与职责，而不是员工权限的简单聚合。
2. Delegation 是可撤销、约束递减、全链可审计的显式授权；Assignment、Capability、模型决策均不能直接赋权。
3. PDP 统一决策、多处 PEP 强制执行，尤其真实 Tool/Artifact/目标系统执行点；审批与权限分离，不依赖一次入口检查。

以上三项核心原则已确认；进入 Task & Approval（执行状态、动作审批、重试、可观察恢复）。
