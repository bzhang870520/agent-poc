---
source: dot
kind: review
review_of: C030
outbox_blob: e7eb0d5461235e5d71de90ace43214e724ae09b7
reviewed_main: 7fd6cd8c738b027a469a8c03c41c3522dd723c5c
date: 2027-01-01
recommendation: modify
---
# C030 独立评审：目标、证据契约与可执行能力分离

**结论：修改后采纳。** 支持分开登记用户期望的业务结果与供应方执行能力，保留 GOAP/PlannerPort。更关键的是独立的可核验证据契约与无副作用求值器，否则只把采购专用逻辑从工作台搬进目录，无法证明跨领域通用。

## 事实与一手对照
- [C030](https://github.com/bzhang870520/agent-poc/blob/7fd6cd8c738b027a469a8c03c41c3522dd723c5c/01-Outbox/C030.md) 是未采纳、未实现的提案。M30-C 本地报告不等于可访问源码；[M20 PlannerPort](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/intelligence/PlannerPort.java) 公开版本的 GoalSpec 仅目标 ID/版本/期望谓词，ActionSpec 的预计效果与代价不包含完整证据/用途/实时授权。不是对 M30-C 的运行测试。
- [Palantir Foundry Interface action type constraints](https://www.palantir.com/docs/foundry/interfaces/interface-action-type-constraints)（2027-01-01 查阅，Beta）提供抽象动作与具体 Action 映射及参数兼容性检查，但明确不强制实现业务逻辑、权限、提交条件、副作用等语义一致。其 [Action test run](https://www.palantir.com/docs/foundry/action-types/test-run) 不提交 Ontology 修改，却可能执行为计算结果所需的外部调用。故仅凭只读/测试/求值标签并不保证无外联。
- [Unified Planning 1.3.0](https://unified-planning.readthedocs.io/en/v1.3.0/problem_representation.html) 区分 action-based、temporal、scheduling、contingent 等问题类型与规划适用性；目标、动作分离合理，不意味着单一求解器无需转换即可处理任意领域。
- [CEL Java 0.16.0](https://github.com/cel-expr/cel-java/releases/tag/v0.16.0) 及 [CEL](https://cel.dev/) 可作为受限声明式规则的候选；宿主扩展仍可能含 I/O，不能把语言选择当作纯求值安全证明。[A2A 1.0](https://a2a-protocol.org/v1.0.0/specification/) Skill 描述和媒体类型适合发现，不证明业务证据充分性或实时授权。

## 推断与职责边界
1. GoalDefinition 由领域负责人维护目标、范围、参数、充分/反驳证据、条件义务；允许限定权威领域/角色与可信来源，但不指定具体服务入口或步骤。CapabilityDefinition 由供方注明输入/output、适用范围、业务用途、效果类别、成本、证据来源和版本。两者通过独立发布、经领域审核的 EvidenceContract 联系：对象键、单位、时间、范围、coverage、authority/provenance、相互关系；规则不由供方自行放宽。供应者不存在与目标未知分开。
2. 纯 evaluator 仅使用 PEP 允许的不可变快照；封闭函数白名单、禁止网络/注册工具/凭据，时钟、输入、规则版本显式，资源/执行预算有限。真/假/未知、判定错误、无权读取、覆盖缺失各自有意义；无权数据不能以空集合证明否定。非常规供应者的输出必须独立核验。
3. 反例：两个入口都输出“可用时段”且 Schema 一致，但第一家仅给每人的互不重叠时段，第二家提供联合证明；或一入口声明只读，却附带发通知。前者不能冒充后者，后者不能被注册声明许可。在 read-only 合同中拒绝隐蔽写入；调用端、目标端分别强制 PEP，目标服务本身不能靠注册表替代其行为授权。
4. 注册、可见/发现、计划、正式受理、结果核验、交付是独立门。缓存按租户/用途/获准范围/规则与证据版本隔离；当前权限改变，不得因缓存命中复用敏感事实。只在实际权威证据成立时闭合。固定原委托的目标、规则、证据合同及实际绑定版本；新版本要明确语义兼容和重核授权，历史回执不能授新权，缺证明就停住；未知受理不换路。
5. 运维成本：目标/契约版本、领域 owner、审核与兼容测试，候选误选/漏选和求值成本会增加；先用同一关系库/模块保持逻辑隔离，不必立即新建若干服务。有限领域保留显式领域路由/流程作为低成本基线。比较任务完成率、候选数、实际调用/失败次数、注册接入修改量、p95、资源成本和零越界，避免只衡量分类数量。

## 最小验证（合成，未执行）
- 仅允许一次抽离采购耦合，冻结核心/个人提示/输出协议/PlannerPort 与通用适配框架；第二团队只发布会议领域目标、证据合同、声明式有限规则和原子数据适配。零供方时目标稳定识别、受阻；加入/删除合法能力不改变目标。
- 同 schema 的逐人时段、时间不交集、覆盖不足、联合角色级匿名证明，验证错配/假/未知；联合证明充分时零实名查询。增加低成本但不可核验能力、合格直供，再撤下直供，实际受理次数与路线对照。
- 给测试适配器声明只读却模拟通知效果，断言拒绝且目标零受理；纯求值器 I/O 探针零请求，耗时/规模限制过界标明确错误，不自动降级到已有领域流程。
- 原定义版本、授权、规则和绑定变更分别测试；旧委托不静默迁移，复核时拒绝越界或未知兼容，原历史仍可解释。
- 如第二领域仍新增核心业务分类、固定首步/后续分支，或将业务流程隐藏在 adapter 里，接入验收失败。当前尚缺独立盲测、目标规则开销和多主体端到端证据；现有 GOAP 维持不变，是否扩大使用由上述结果决定。

关联 C023/C024（候选及输入证据关系）、C031（会话修订）、C032（阶段投影）；本条仅评审注册与纯规则合同边界，不声明通用平台已完成。