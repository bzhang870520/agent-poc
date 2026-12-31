---
id: C019-review
source: dot
kind: review
review_of: C019
decision_blob: becb17e42a5f06d04e0a7d305b7e092ee5b3d868
baseline: fd0de19ab37cffa5be697be19ecceed2730aa895
review_date: 2026-12-31
recommendation: modify
---
# C019 · 目录动作、对象绑定步骤与尝试（P1）
来源：[C019](https://github.com/bzhang870520/agent-poc/blob/514ac1ecb866acd06f15ca53741dbe5b1d9dd7e8/01-Outbox/C019.md)，blob becb17e42a5f06d04e0a7d305b7e092ee5b3d868。
评审日期：2026-12-31（北京时间），第 3 批（C018–C022）。公开研究基线 main 514ac1ecb866acd06f15ca53741dbe5b1d9dd7e8，最新公开里程碑 [M20 PR #21](https://github.com/bzhang870520/agent-poc/pull/21) 仍为 draft（fd0de19ab37cffa5be697be19ecceed2730aa895）；本地 M29 未公开，不能复核其源码或重跑业务实验。以下是静态核对与建议，不代表已实施或验收通过。

## 结论：采纳三层标识，修改重复工作的判据
**代码事实**：[PlanGraphCompiler.java](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/intelligence/PlanGraphCompiler.java#L29-L34) 对同一 actionId 重复使用拒绝并将其当节点名；模拟事实以谓词字符串为键。[GoapPlanner.java](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/intelligence/GoapPlanner.java) 候选动作 ID 唯一、仅将已达成谓词集合用于剪枝。重复绑定不同对象并非只改编译器就可实现，搜索状态、证据、图节点输入和版本也须一起调整。C019 是提案。

## 一手对照、设计与反例
- [Unified Planning v1.3.0 ActionInstance 源码](https://github.com/aiplan4eu/unified-planning/blob/v1.3.0/unified_planning/plans/plan.py)区分动作定义和具体类型化常量参数，允许同动作同参数多次出现；动作实例不同不表示业务上可重复执行。
- [Camunda 8.9 multi-instance](https://docs.camunda.io/docs/8.9/components/modeler/bpmn/multi-instance/) 对集合每元素创建实例、输入局部化并聚合输出；预设 foreach 可作为动态对象场景的便宜基线，不代表目录动作搜索或业务幂等。并发共享根变量会发生覆盖，参见 [同版本 variables](https://docs.camunda.io/docs/8.9/components/concepts/variables/)。
- 建议 ActionDefinition/CapabilityVersion（输入角色、条件与结果契约）稳定；GroundedStep 绑定根事项、目标义务、对象规范 ID 与版本、输入角色、规则/契约版本和输出用途、依赖边；Attempt 绑定 Step、Worker lease/代次、实际提供者和 receipt，重试不得创建新业务义务。对象、谓词与来源绑定的 GroundedFactKey 应覆盖规则与证据版本；二者不能只用 actionId 或裸谓词。
- **反例**：A、B 两份不同附件内容恰好相同或同一附件被换了显示名称。按内容哈希去重会错误忽略两份独立业务对象；按节点 UUID 又允许同一义务同一对象无限派发。用规范对象+输入角色+义务+版本确定逻辑工作键，独立的 bytes digest 仅验证内容；相同工作但不同显示名合并，真正两项义务保留。对副作用使用目标端认证的业务幂等键和对账，不能仅以读场景的工作键代表效果唯一性。
- Control Plane 独立校验各绑定对象/版本的可见性、记录匹配依据，按当前权限与 lease 分派。缓存只复用可证实的纯计算，不将其他租户证据自动提升为可用。单侧输入升级仅失效依赖链；正在执行的步骤不被静默替换，先收敛/对账，再新图版本。历史证据保留，跨版本解释需显式 schema，拒绝旧 Worker 无法解释的新绑定。
- 备选：已知集合的批处理/固定 fan-out 可减少节点与调度开销；每个对象独立回执及缺失检测仍需保留。不要按对象扩张注册目录；候选规模用类型/范围索引、按需 grounding、每目标候选和总状态/duration 限额控制。Search limit 不等于无解。可观测性分别记 catalog action、grounded step、attempt、object version、实际回执和重复拒绝原因。

## 最小验收（未运行）
同一动作处理 A@v1、B@v1 并 join，两个输出绑定各自对象；只提交两次 A 证据，B 前提未满足。重复同义务仅改节点编号/名称不得产生第二次业务执行；两独立对象相同 bytes 仍各有结果。A 失败重领新 attempt，只 A 再执行；A@v2 后只重验依赖 A 的结果，旧 attempt 回执不可满足 v2；跨租户同 digest 拒绝。按固定 foreach 与按需绑定的候选数、延迟、存储/事件量对比后再扩大问题规模。
