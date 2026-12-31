---
id: C021-review
source: dot
kind: review
review_of: C021
decision_blob: d23bab65774a561c021f0baea029cfdf1cc2f3a7
baseline: fd0de19ab37cffa5be697be19ecceed2730aa895
review_date: 2026-12-31
recommendation: modify
---
# C021 · 按证据发现能力与具体契约解析（P1）
2026-12-31 第3批（C018–C022）；[决策](https://github.com/bzhang870520/agent-poc/blob/514ac1ecb866acd06f15ca53741dbe5b1d9dd7e8/01-Outbox/C021.md) blob d23bab65774a561c021f0baea029cfdf1cc2f3a7。本地 M29 507398d 未公开，公开 M20 fd0de19ab37cffa5be697be19ecceed2730aa895；纯方案评审，未运行。
## 修改后采纳
**事实：** [PlanningCatalog](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/intelligence/PlanningCatalog.java) 固定5动作/4目标，DB 仅 enable/revision；[PlanService](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/intelligence/PlanService.java) 短事务捕获快照、事务外规划、受理重校验；[Registry 原设计](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/docs/capability-registry-v0.1.md) 区分注册、发现、解析和 PEP。不能仅添加执行入口即得到动态证据发现。
- Google Agent Registry REST v1/v1alpha（2026-12-31 [搜索文档](https://docs.cloud.google.com/agent-registry/search-agents-and-tools?hl=en)、[REST](https://docs.cloud.google.com/agent-registry/reference/rest)）支持关键词/前缀和自然语言搜索、借助描述和 schema。是托管目录参照，不证明组合语义或成功执行。
- [A2A 1.0](https://a2a-protocol.org/v1.0.0/specification/) AgentCapabilities 为协议能力，AgentSkill 描述、标签、MIME 与安全要求并非业务结果语义；Card 是候选资料。JSON 输出、自声明权限均非证据。
- [Fast Downward 26.6](https://www.fast-downward.org/26.6/documentation/exit-codes/) 区分可证无解和搜索不完整/限制/超时；[CWL 1.2](https://www.commonwl.org/v1.2/Workflow) 类型兼容和显式连接是组合前提，并非保证业务语义正确。

## 设计推断
领域定义 EvidenceContract（对象/键、语义版本、粒度、时间、完整性）；接入方给映射/范围保证，能力方版本化输入用途、前提、预期证据与副作用；运营方维护具体 binding。对 Need(contractRef, scope, purpose, constraints, contextRevision) 先按调用者可见范围、可信版本和硬条件匹配索引，返回匹配依据与有效期；语义搜索仅作候选召回，不放宽约束。工具描述不可信，拒绝理由也不得泄露不可见能力。规划适配器做 bounded backward AND-OR：目标缺证→若干生产动作→各前提，按对象/时间/契约/权限/事实快照 grounding，发现循环；深度、候选、状态、时间成本有界，截断明确 SEARCH_LIMITED，不是无解，更非业务无差异。Registry 不自己计划或执行，仍解析明确契约；CP 在受理/派发独立核实授权、实际 binding、审批/效果。注册只影响有效等待目标重新评价（按 goal+need+registryRevision 去重），不能直接创任务或替换在途主体。版本/撤权变更触发失效；旧记录历史可查，新受理重验；未知写入先对账。
**反例**：名称相同的工具只给总数，不能满足净收货逐行证据；从未见过名字但有经验证契约的归并工具应可发现。仅依赖 LLM 语义相似度或 AgentCard MIME 会错选。备选固定条件分支/明确注册映射更便宜，先对比，非要动态组合再扩展小型本地索引；不先建设独立本体/检索服务。

## 最小验收（未运行）
冻结 planner、提示和动作，加入未知名但合格的归并→应发现流水→标准事件→净额→比较路线；相似名仅总数拒绝。加入循环、两来源、超过 top-K 的有效动作，记录访问数及截断而非宣告无解。附件-only 时外部读取/发送/写入调用全0，即便工具高分；跨租户候选不可见，拒绝原因不泄露。注册后改 binding/revoke/断 provider，再重复事件：旧 proposal 拒、有效等待目标至多重估一次、在途不替换。对照简单路由，量化首个有效结果时间、候选规模、P95 规划耗时、索引维护/失效开销、调用/成本、零越权。新增工具声明不等于已经可执行；C022 负责语义组合证据。
