# 架构参考来源与自主设计边界（v0.1）

核对日期：2026-12-29。本文区分公开架构参考、标准兼容、自主设计提案与实现验证。不是源代码移植清单，也不宣称任何参考产品已提供本项目完整能力。

| 参考 | 已核实的公开设计 | 本项目借鉴及边界 |
|---|---|---|
| [Google Gemini Govern](https://docs.cloud.google.com/gemini/platform/govern)（托管产品文档） | Agent Identity、Registry、策略、Gateway、可观测性；通过网关控制网络交互 | 核心控制面治理三类对象（身份/资源/策略）分离；增加组织委派、TaskGraph、持久 Inbox、Worker 调度语义。不是 Google 托管治理套件的完整开源复刻。 |
| [Google Agent Registry data model](https://docs.cloud.google.com/agent-registry/data-model)（托管产品数据模型） | 人工注册使用可写 Service 和只读发现投影；自动摄取亦可直接形成发现资源 | 注册、摄取、发现、解析证据四层；企业版本化 Capability 不等价于被发现的工具/Skill。 |
| [DeepSeek Harness v0.4.0-rc.1 README](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.4.0-rc.1/README.md)、[候选版发布说明](https://github.com/deepseek-ai/deepseek-harness/releases/tag/dsh-v0.4.0-rc.1)（开源，开发者预览） | Cordis 插件化组合、运行时服务/生命周期、Agent 创建与 Session API 以及上下文和工具机制持续演进 | 执行面的可替换 Harness 与版本适配方向；企业身份、委派、能力注册、任务图及事实源留在控制面。当前 PoC 未复制 DSH 插件实现、不绑定 Node.js/Cordis；API 变化需适配验证。 |
| [Google ADK Java v2.0.0](https://github.com/google/adk-java/releases/tag/v2.0.0)（开源 SDK） | Agent、函数、工具、嵌套 Workflow 可作为图节点；Workflow 与 Agent 共用 Runner，事件持久化支持运行恢复 | 参考图节点组合、异构执行及恢复，但内部 TaskGraph 负责跨主体/Runtime 协作的任务状态及版本化关系，不等价于 ADK 的运行时 Workflow。 |
| [A2A 1.0](https://a2a-protocol.org/v1.0.0/specification/)（开放协议） | Agent Card/Skill、Message、Task、Artifact、异步查询订阅、扩展协商 | 直接参照协议进行兼容映射；企业 Capability typed schema、TaskGraph依赖、委派/权限、独立内部 revision 并不是 A2A 原生提供。 |
| [Microsoft Agent 365 Identity](https://learn.microsoft.com/microsoft-agent-365/developer/identity)（商业产品文档） | Blueprint 与 Agent Identity 独立；自主与代表用户的令牌模式，独立权限和生命周期 | Definition/Identity/Assignment/Instance 独立；保留实际 actor 与被代表主体，区别运行身份和授权归属。 |
| [Workday ASOR](https://www.workday.com/en-us/ai-platform/agent-system-of-record.html)、[Agent Security](https://doc.workday.com/admin-guide/en-us/workday-ai/agent-security/concept--agent-security.html?toc=1)（商业产品文档） | Agent 与 HR/财务组织治理相联系；独立身份及代表执行安全策略、审计关系 | Agent 原生组织与传统组织主数据通过稳定引用连接，不重复构建 HR 系统；Assignment 不直接授予权限。 |
| [OpenAI Codex as a platform](https://developers.openai.com/blog/codex-as-a-platform)（开源 Harness/客户端协议的官方介绍） | App Server 对外提供 Thread、Turn、事件和审批交互 | 参考 Runtime/客户端边界、运行事件和审批恢复；Control Task 不等同于 Codex Thread/Turn。 |
| [AgentScope Java v2.1.0-beta2](https://github.com/agentscope-ai/agentscope-java/releases/tag/v2.1.0-beta2)（开源，Beta） | Durable 执行、持久化状态、宿主断线/恢复、Worker 协调 | 参考 Session/Checkpoint 与状态持久化的契约、运行替换验收；本项目没有直接依赖其尚未最终发布的 Durable API。 |
| [AWS 幂等 API 设计](https://aws.amazon.com/builders-library/making-retries-safe-with-idempotent-APIs/)、[RFC 9110 §13.1.1](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.1) | 客户端意图键与安全重试、条件写入 | 企业控制面受理、动作幂等、目标端版本校验，分别定义事实源；不宣称全链 exactly-once。 |

## 自主设计的核心

1. **面向 Human + Agent 组织的控制面**：企业员工/岗位/部门/职责使用组织主数据，Agent Definition、Identity、Assignment、Capability、Delegation 为独立对象。员工 Agent 是能力提供者而非能力本身，组织 Agent 是与业务责任对应的智能主体，并不等于 Router 或 Worker。
2. **Intelligence / Control / Execution 三平面**：智能决策形成业务目标与计划；独立控制面持久化、授权和调度；执行面承载可替换 Runtime（DSH、ADK、AgentScope、Codex 或其他执行器）。
3. **TaskGraph 与 A2A 映射**：内部动态图协作、类型化能力匹配、图依赖和授权互不混淆；外部遵循开放协议，不要求对端理解私有 TaskGraph。Agent Message Gateway 与 Worker Gateway 分责，员工离线不取消组织任务。
4. **工程收敛**：Task、Attempt、Action、Approval、Delivery、Session 事实源独立；GraphRevision/TaskRevision/LeaseEpoch/PermissionEpoch 分离、实际执行点授权、持久受理、对账和离线投递分别验证。

这些是针对企业 Agent 目标形成的组合设计，并不主张单个模式都是业界首次出现或已经具备生产能力。当前 [跨模块评审与 PoC 范围](integration-review-poc-v0.1.md) 是待验证方案；尚未运行实际接口、跨 Harness 互操作、审批竞态或持久恢复测试。
