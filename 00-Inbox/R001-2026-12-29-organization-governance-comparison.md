# R001 · 独立 Agent、组织身份与执行点治理（历史研究补录）

- 历史范围：2026-11-09 的企业 Agent / Glean 架构讨论、2026-12-21～28 的组织智能体/Registry/PEP 研究；2026-12-29 复核公开文档。仅总结项目相关技术判断，不公开对话原文。
- PoC 比较基线：M20 [fd0de19ab37cffa5be697be19ecceed2730aa895](https://github.com/bzhang870520/agent-poc/commit/fd0de19ab37cffa5be697be19ecceed2730aa895)；已有 [architecture-reference-matrix](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/docs/architecture-reference-matrix.md) 已含 Workday、Google Agent Registry、Microsoft Identity，故本补录仅增加尚缺的 Glean 对照与 Connected Platforms 边界、具体验收。
- 来源均为厂商公开文档（不是独立生产实测）。

## 事实与项目差异

| 来源 | 可确认的外部设计 | 对 M20 的增量启发 |
|---|---|---|
| [Glean Independent agents](https://docs.glean.com/agents/independent-agents)，2026-12-29 查阅 | 共享工作流脱离某次个人会话；Agent profile/principal、触发者、服务凭证、知识范围及发布管理分开，具体可用性依部署 | 组织 Agent 是承接职责的主体，不是 Worker 或定时器；项目负责人发起任务，不等于替代产品/测试 Principal |
| [Glean 2026-10-01 Agent Identity 发布](https://docs.glean.com/release-notes/releases/2026-10-01-october-release)；[2026-12-03 release 573](https://docs.glean.com/release-notes/releases/2026-12-03-december-release) | 管理员治理的服务凭证／知识范围；支持独立执行身份。不同连接器/版本覆盖有差异 | AgentIdentity、实际执行 Principal、被代表主体、CredentialRef 和审批责任分开；不是一个 agentId 自动获得全部连接器权限 |
| [Glean Knowledge profiles](https://docs.glean.com/administration/managing-agents/knowledge-profiles) | Shared/public 与 User data 查询范围不同；共享回答限制私人凭证路径；按 URL 等其他动作有自己的访问控制 | 结果受众治理独立于知识检索权限；共享项目发布证据不意味着其他角色能读取私有 draft/Session/Trace |
| [Glean Agent security](https://docs.glean.com/administration/protect/ai-security/agent-guardrails) | 配置扫描与运行时访问策略有不同用途；工具调用前检查输入、返回后限制数据 | PEP 必须在实际 tool/write 前检查权限/版本，并在披露前检查结果；后置过滤不能撤销真实外部写入。历史文档的策略求值故障容忍行为需按当前具体策略再复核，不照搬到业务授权 |
| [Glean SharePoint permissions](https://docs.glean.com/connectors/native/sharepoint/security/permissions) | 权限更新与抓取配置、完成有关；没有固定刷新保证 | 内容时效、权限时效、撤权路径分开；缓存的 ACL 或 Registry 健康状态不可作为长期授权 |
| [Microsoft Agent 365 Connected platforms](https://learn.microsoft.com/en-us/microsoft-agent-365/admin/connected-platforms)、[Agent registry](https://learn.microsoft.com/en-us/microsoft-agent-365/admin/agent-registry) | 同步外部 Agent Inventory 和支持的 telemetry 与直接调用 Agent 是不同能力；连接只读为默认，当前文档另列显式管理员删除同步 Agent 所需可选权限 | 跨平台发现与治理可见性 ≠ 运行调度；Registry projection 不自动获得调用权。例外管理动作应有独立授权，不能将整条连接说成永久绝对只读 |

## 推断 / 反例（架构建议）

1. 角色任职 Assignment 不等同于 Delegation。M20 的五种 fixture role 证明独立角色拥有 Task 与项目共享 Evidence 的分离，**未实现**现实 HR/组织/有效期/替岗、跨企业身份或服务凭证代理。
2. 独立 Agent 与 ReAct/GOAP/Workflow 正交；前者是职责/身份/运行生命周期，后者是执行路径选择。不要因一个 Agent 被注册或存在 A2A Card 就赋予执行权限，也不要把共享知识权限等同于私人消息授权。
3. 用 PIP/PDP/PEP 作功能分层是本项目设计归纳，不宣称厂商内部服务按这些名字实现。风险写操作中策略未能求值必须 fail closed；普通可观测性系统降级与授权拒绝分开。外部厂商文档无可验证的跨平台事务、一律恰好一次、强一致 ACL 声明。

## 建议 Codex 可复核的小验收
- **角色换任**：Project Assignment A 在发出后到期，B 继任；A 持有的旧 Task/Grant 在实际执行点拒绝，B 可经显式授权复领，交付对象和审计同时区分前任/继任；graph/revision 不因组织变更自动扩大权限。
- **检索与受众**：私人文档由某角色可读、其他项目成员不被授权；发布项目摘要只允许合规的 shared evidence，不能通过 Trace、附件或派生内容泄露私人数据。验证源 ACL 已撤销但发现缓存未更新时拒绝下一次受保护动作。
- **发现-调用互斥**：仅有第三方 inventory 读权限和 Agent Card 时可以登记/发现，但禁止实际执行；必须获取有版本、作用域、时效的 Delegation/CapabilityBinding 后才调用。撤销或禁用后历史证据仍可读、新 resolution 拒绝。
- **缺口**：真实 IAM/组织目录、跨 Harness 凭证代理与访问点统一、外部权限变化信号的端到端实测；本研究不启动厂商服务、不声称真实接入。
