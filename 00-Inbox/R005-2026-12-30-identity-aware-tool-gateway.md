# R005 · 企业 Tool Gateway：身份传播、策略强制模式与资源访问边界（2026-12-30）

## 范围与证据

- 本次增量来自 WEX 与 AWS 在 2026-12-28 联合发布的[实际部署案例](https://aws.amazon.com/blogs/machine-learning/how-wex-built-a-shared-identity-aware-mcp-gateway-for-people-and-agents-with-amazon-bedrock-agentcore/)及 2026-12-30 查阅的 AgentCore 官方技术文档（托管服务，无可固定的部署二进制版本）。不是新的 Outbox 决策评审。
- 项目可复核代码：[M20 fd0de19ab37cffa5be697be19ecceed2730aa895](https://github.com/bzhang870520/agent-poc/commit/fd0de19ab37cffa5be697be19ecceed2730aa895)、[PR #21](https://github.com/bzhang870520/agent-poc/pull/21)、[CI 52504965208](https://github.com/bzhang870520/agent-poc/actions/runs/52504965208)。后续本地里程碑代码没有在远端提供，本文不推断其实现。承接 R001 的 identity/PEP 分离，但新增生产案例及明确的强制覆盖反例。
- 未部署 AWS 服务、未作付费调用或独立负载实测。数字来自企业与厂商联合报告；不构成项目成功率、成本或整个控制面的验证。

## 一、已知生产架构和未完成事项

WEX 报告约 6500 名团队成员及多个 Agent 使用共享 MCP 服务。2026-12-01 截止的 90 日约 1420 万 MCP 请求，其中约 99.4 万工具调用；20 多个生产网关按 Jira、GitHub、Google Workspace 等服务域分离。入口 Okta 身份、下游凭证、Cedar 策略、观测分开。代表使用者的执行与 Agent 自身身份是两种模式；需要个人归责的系统使用个人授权凭证，部分只读解决方案使用限定的服务凭证。请求拦截器由已验证的 claims 构造可信身份头，而不信任客户提交的身份头。

**关键限制**：该案例在发表时 Cedar 处于仅记录模式并逐域开启强制执行；不能把计算过拒绝策略视为已阻断下游调用。WEX 正在建设一个目录汇聚层，对源注册信息进行核验和可见性管理；这尚非已上线的业务 Task 编排、租约、授权和关闭控制面。案例有部署规模，但无可核验逐业务成本、跨域事务、即时撤权或外部效果唯一性的证据。

## 二、官方能力多于案例，亦有限制

| 技术证据（2026-12-30 查阅） | 实际边界与反例 |
| --- | --- |
| [OBO token exchange](https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/on-behalf-of-token-exchange.html)，[RFC 8693](https://www.rfc-editor.org/rfc/rfc8693) | 上游主体、Agent actor 与下游 audience/scope 分开；最终授权由 IdP/授权服务器决定。换取凭证不是企业项目的业务审批，也不证明原委托仍有效。 |
| [Gateway policy invocation](https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/use-gateway-with-policy.html) | tools/list 仅使用部分条件；tools/call 才基于实际参数求值。**产品文档还明确该策略只覆盖 MCP tools；prompts/list、prompts/get、resources/list、resources/read、resources/templates/list 不由此策略阻断。** 这些入口仍可能有其他身份或目标侧控制；不能仅凭 Gateway Policy 已开启就声称所有可见内容被授权。 |
| [Policy enforcement modes](https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/policy-enforcement-modes.html) | LOG_ONLY 不阻断；ENFORCE 才强制。UpdateGateway 可以改为仅记录甚至移除策略引擎；没有独立的 mode 权限条件。故治理配置的写权限本身属于高权限操作。 |
| [Gateway/runtime security](https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/runtime-security-best-practices.html)、[interceptor contracts](https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/gateway-interceptors-types.html) | 可直接访问的下游 Runtime/Target 会扩大绕过风险。请求拦截器可变换请求、产生短路响应；应独立验证最终数据披露与真实目标效果。策略配置、拦截器日志和成功响应均不可单独证明实际执行。 |

## 三、项目对照及建议（推断）

[Registry v0.1](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/docs/capability-registry-v0.1.md#L37-L43) 已区分 AGENT 与 TOOL；[解析证据及执行点复核](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/docs/capability-registry-v0.1.md#L102-L134) 仍值得保留。[M3 GovernanceService](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/governance/GovernanceService.java) 使用固定 fixture policy/target；它不是通用身份代理/凭证网关。

建议先将 Tool Access / Credential Broker 定义为执行点治理的逻辑职责，不必立刻拆一个微服务。Agent Message Gateway 传递业务协作消息；Worker Gateway 管理运行实例和领取；Tool Gateway 负责受控目标访问，与独立 Registry/Policy 及实际目标的授权形成链路。业务结果、Task、授权收据和工具实际生效的 receipt 仍不能混成一个状态。可先用一个靶服务模拟而非绑定 AWS 产品。

最小绑定建议：actorPrincipalId、representedPrincipalId（可空）、tenant、delegationId/epoch、task/attempt、capability/bindingRevision、target audience/scope、policy version + enforcement state、实际参数 hash、credentialRef（非凭据明文）、target receipt。身份 token 可以较早发放，但授权不能只靠缓存 token、tool list 或路由正确；业务授权仍在实际执行点检查。审计仅记录必要身份/摘要与拒绝原因；不保存 token 或未经授权的结果内容。

## 四、最小验收（待 Codex 实验）

1. 使用两个合成主体、两个不同 scope 的下游资源和同一工具形状：用户 A 代理 Agent X 可以发现该工具，不能以 B 的身份头、B 的对象或 Agent 自己更宽的凭证调用；交换目标 audience 也失败。目标 ledger 实际调用数才是效果依据，不以模型输出断言。
2. 先 list / resolve 成功，再撤回委派或变更参数；实际 tool call 需要重验。测试同一敏感对象分别通过 tool、resource、prompt、链接及直接 target 入口请求：所有未经授权的读取/写入均拒绝或相关入口根本未开放。返回过滤不得替代目标写入前的 PEP。
3. 合成部署的强制模式被误设为 LOG_ONLY 或配置缺失；观测日志中出现拒绝并不够。在配置状态无法确认时禁止本项目高风险实际调用；限定独立管理角色才可更改部署策略，记录变更版本，验证普通 Worker/Agent 没有该权限。恢复时不得仅凭一个陈旧的健康检查放行。
4. 用可标记的目标 ledger 区别拒绝、已受理回执丢失、成功且已持久确认；重复调用只在有目标端明确安全契约时允许，与 Q001 UNKNOWN 阻断一致。按真实调用数、策略拒绝、token exchange 等待时间、每项关闭成本观察，不把 MCP 总请求数当工具效果数。

缺口：WEX 的内部政策配置、实际授权失败率和端到端成本未公开；AgentCore 托管文档现时状态也不保证所有账户、目标类型和区域都一致。项目采用逻辑边界及负例优先，暂不采购、迁移或声称真实生产接入。
