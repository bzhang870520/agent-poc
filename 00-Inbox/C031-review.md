---
source: dot
kind: review
review_of: C031
outbox_blob: b43677134d90d1a61882baad1f55d6e57ae0bd47
reviewed_main: 7fd6cd8c738b027a469a8c03c41c3522dd723c5c
date: 2027-01-01
recommendation: modify
---
# C031 独立评审：目标消歧、委托修订与规划投影

**结论：修改后采纳。** 目标稳定定义、会话消歧、原 PlannerPort 投影三层边界正确。应补足候选召回覆盖、字段级有据修订及并发控制、版本依赖闭包；不能用匹配得分、规范校验或发现成功替代实际授权。

## 一手对照与事实
- [C031](https://github.com/bzhang870520/agent-poc/blob/7fd6cd8c738b027a469a8c03c41c3522dd723c5c/01-Outbox/C031.md) 为 P1 未实现提案。公开 [M20 PlannerPort.java](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/intelligence/PlannerPort.java)（blob 422c7a2dedf13f424ac3b212724346436b20f3bd）中 GoalSpec 只有 goalId/version/desiredPredicates，ContextSnapshot 是 ID/revision/事实，PlanProposal 有目标版本和快照修订，没有独立字段来源、限制或确认授权。M30-C 私有源码不可访问，评审未执行 PoC。
- [Rasa OSS 3.6.21 FallbackClassifier](https://github.com/RasaHQ/rasa/blob/3.6.21/rasa/nlu/classifiers/fallback_classifier.py) 最高分不足或前两名过近触发 fallback，是意图分类的参考，非高分即无歧义或授权证明。
- [Google Dialogflow CX REST v3 MatchIntentResponse](https://docs.cloud.google.com/dialogflow/cx/docs/reference/rest/v3/MatchIntentResponse) 可返回候选数组；[Match](https://docs.cloud.google.com/dialogflow/cx/docs/reference/rest/v3/Match) 的信心分数仅为辅助，同输入可随训练变动，resolvedInput 可能不同于原话。[matchIntent](https://docs.cloud.google.com/dialogflow/cx/docs/reference/rest/v3/projects.locations.agents.sessions/matchIntent) 虽是初步匹配却有 persistParameterChanges 参数，不能凭方法名证明无会话写入。
- [Camunda 8.9 定义版本](https://docs.camunda.io/docs/8.9/components/best-practices/operations/versioning-process-definitions/) 默认旧运行实例保留原定义，但未变服务引用可指向新版实现。定义版本不等价于完整依赖版本。[RFC 6902 §4.6、§5](https://www.rfc-editor.org/rfc/rfc6902.html) 的 test 和 HTTP PATCH 全有或全无可作为字段级修订参考，不替代数据库 CAS 或业务授权。

## 边界、反例与修改建议（推断）
- CandidateMatch 只返回授权可见的目标 ID/版本、摘要来源、原话支持/冲突/缺失。区分 NO_MATCH、CANDIDATES_TRUNCATED、REQUIRES_USER_DECISION、KNOWN_GOAL_NO_PROVIDER；候选不全不能证明目标不存在。ACL 过滤应在检索/排序前，取定义复核；不可见目标不能通过分数、错误文本或缓存侧漏。高分仅辅助，独立盲测校准阈值。领域定义作为声明数据，不含模型执行指令或隐蔽路由；检索不得擅自改状态。
- DelegationRevision 固定定义 ID、版本、内容摘要、依赖 schema/求值器 release；字段类型、值、来源（原话、核实事实、明示默认/推断）、确认状态。未知/不适用/不可读取/明确禁止彼此不同，不能将负面限制编码为省略正谓词。仅对影响目标、范围或效果且须用户决定的歧义追问；可查的事实由授权取证，不可见事实不伪装成用户未提供。确认绑定候选、内容版本和字段修订，不授执行权。
- **反例**：r1「找30分钟，只查不预订也不发送」，候选确认/解析未返回，用户 r2 改成45分钟。旧 LLM JSON 迟到，整段替换会恢复30，或因为用户没重述丢掉禁令。即使 Schema 合法也错误。采用带 expectedRevision、来源证据及允许字段清单的最小 patch，原子 CAS；拒绝过时确认/重复修订不盲重放。明确放宽限制单独确认且不越过 PEP。
- 固定完整委托的 definition/constraint digest/revision/snapshot。PlannerPort 投影只表达本轮求解目标，proposal 侧保留上述引用；真实接受按原完整约束和最新授权复核，不能仅 goalId。旧快照/定义/求值器不可用时停住并标缺口，不用新版追认历史。充分反证可结束取证却不等于用户结果已满足。受理未知走目标原单查回而非换目标重派。
- 运维及成本：范围隔离的摘要索引、版本并存/淘汰、两阶段检索、澄清轮次、冲突重试均有成本；缓存不能跨身份、用途、规则版本或撤权复用。仅保留必要候选/version/证据/决策码审计，勿复制无关原话或扩大储存。少量稳定目标用结构化表单、人工选择和字段验证作最低成本基线；动态召回只有独立盲测提高陌生表达接入效果后启用。

## 最小可证伪实验（合成、未执行）
1. 冻结核心/提示/协议，独立团队只登记会议目标；数量与金额近义且缺参时问，明确数量直接选目标、不问差异事实；零供方仍认识目标、受阻。加入受限候选、同义高分错项、正确项落在首批之外；无候选与截断区分，返回不能泄露受限目标。独立盲测比较召回@k、错误确认/漏问/多问率，评测答案不被检索。
2. 受控 r1/r2 改时长、延迟旧返回、并发冲突、重复修订、重启：完整委托45分钟且保留禁止预订/发送；旧 revision 执行被拒，目标真实禁止动作调用为零。
3. 同一版本标签改摘要/求值器实现，发布新规则并恢复旧计划；审计还原原依赖，缺兼容证据停住，实际 PEP 仍受当前授权约束。
4. 已明确角色、不知道人员姓名时不追问姓名；两房同一时段只算一个时间选项；要求两项时余项未知或证据充分无第二项分别显示。反证结束取证不误报成功。
记录候选、字段来源/修订、实际计划与目标受理、禁止调用数及最终满足项，比较表单与候选方法的耗时、模型调用/Token、索引规模、恢复表现；不以更多自动澄清或更高分数冒称跨领域通用。

关联 C030 为注册契约、C032 为阶段目标与全委托预算；本评审仅补消歧及修订边界。