---
id: C018-review
source: dot
kind: review
review_of: C018
decision_blob: 1d7c06b30494aa41b7ab6967aa8ab5dd578ae5c8
baseline: fd0de19ab37cffa5be697be19ecceed2730aa895
review_date: 2026-12-31
recommendation: modify
---
# C018 · 分段规划独立评审（P1）
来源：[C018](https://github.com/bzhang870520/agent-poc/blob/514ac1ecb866acd06f15ca53741dbe5b1d9dd7e8/01-Outbox/C018.md)，blob 1d7c06b30494aa41b7ab6967aa8ab5dd578ae5c8。
评审日期：2026-12-31（北京时间），第 3 批（C018–C022）。公开研究基线 main 514ac1ecb866acd06f15ca53741dbe5b1d9dd7e8，最新公开里程碑 [M20 PR #21](https://github.com/bzhang870520/agent-poc/pull/21) 仍为 draft（fd0de19ab37cffa5be697be19ecceed2730aa895）；本地 M29 未公开，不能复核其源码或重跑业务实验。以下是静态核对与建议，不代表已实施或验收通过。

## 结论：修改后采用方向，不先建设通用规划器
把“先取得有用证据、再按条件扩展义务”从固定研发交付路径中拆出是合理的。不是取消研发项目，也不是一切事务都经 GOAP。先证明相较最小条件分支减少无关调用和人工交接，再判断动态能力组合是否值得规划。

**项目事实**：[C017](https://github.com/bzhang870520/agent-poc/blob/514ac1ecb866acd06f15ca53741dbe5b1d9dd7e8/01-Outbox/C017.md) 只报告同一只读合成任务首次轮次（相符与差2单位）都先问异常责任人；不能据此断言完整流程失败或 GOAP 必胜。[M20 PlanService](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/intelligence/PlanService.java) 在短事务取得证据与目录快照、事务外规划、受理时复核；[GoapPlanner](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/intelligence/GoapPlanner.java) 仅支持正事实、单调增长，限制32个候选/谓词、4096个搜索状态；已知真和未知不是同一状态。不能把这个子集当作已实现的条件分支、跨主体通用引擎。

## 参照与反例
- [Camunda 8.9 XOR gateway](https://docs.camunda.io/docs/8.9/components/modeler/bpmn/exclusive-gateways/) 按到达时的变量选择预先定义分支，无匹配且无默认时形成 incident；[ad-hoc subprocess](https://docs.camunda.io/docs/8.9/components/modeler/bpmn/ad-hoc-subprocesses/) 允许 Worker/AI 动态选择已建模元素。两者已能表达固定条件+受限动态活动，不能据此推断任意能力合成、业务受理或权限正确。
- [CEL-Go v0.30.0 partial state](https://github.com/cel-expr/cel-go/blob/v0.30.0/README.md#partial-state) 与 [CEL 语言逻辑运算规范](https://github.com/cel-expr/cel-spec/blob/master/doc/langdef.md#logical-operators) 支持未求值条件/残余表达式，但布尔结果已确定时另一操作数仍可能执行。这是纯求值的类比，不是规划器选型。**反例**：零差异直接返回正确结果，但后台提前调用组织目录；最终输出看不出不必要的信息访问。必须把证据查询调度与纯表达式求值分开。
- 区分 Goal（要求交付、条件义务、禁止行为）、ConditionProvider 的已证实事实与开放义务、Planner 的预期产物、Control Plane 的受理执行；组织 Agent 只接受明确授权目标，而非自动承担用户所有意图。条件为 UNKNOWN 不进入否定分支，外部查询、读责任人、审批、发送/写入分别授权。
- 建议单根 Matter/Task 继续持有已核实结果与开放义务，按版本形成有界 PlanProposal；图 CAS、来源/授权变更独立复核，旧结果按历史保存，不将人工确认、模型预测或未决外部效果写成事实。目录更新仅使有效待办可重新评估；不得重发不确定写入，沿用 M7 的对账边界。部分结果先返回；未证实项明确状态，不能假完成。

## 最小验证（尚未执行）
1. 固定应用、提示、合成输入和授权：全相符/差2/缺明细三组，对比最小 read→compare→guard 与分段规划；记录首次已核实结果耗时、模型/工具实际调用、问人次数、总成本、未决项与零外部写。其中全相符必须零责任人查询；缺明细不得假相符。
2. 固定差2，A“只告诉我差异，不查责任人”，B“有差异再查复核岗位并拟稿，不发送”。A 目录读及问题数均为0；B 即使目录失败也返回已证实差异，明确草稿未完成；B 在全相符也零目录调用。两者外部发送/业务写入为0。区分未请求、未触发、已触发但受阻与已授权。
3. 仅更换一种合法证据提供者，冻结目标和提示；比较简单路由与规划找到替代路径以及搜索超限行为。换岗后旧受理为0；模拟远端已接受但丢回执、重启不重复效果。未验证跨主体前不能宣称多 Agent 闭环。

运维先记录版本化决策/激活原因、证据引用、开放义务与预算，不复制私有文本到 Trace。按段重规划增加 DB/模型往返和冲突；限制重规划次数、总 deadline 和成本，超限交还已核实部分。旧固定图保留原协议；新目标/图结构以显式版本进入，禁止老 Worker 将未知当假。若简单分支同样达标且更便宜，保持它；仅在能力组合或路径显著变化的场景启用 GOAP。
