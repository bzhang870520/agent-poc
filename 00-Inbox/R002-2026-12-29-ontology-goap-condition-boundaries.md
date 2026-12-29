# R002 · Ontology + GOAP：真实、模拟与验证状态边界（历史研究补录）

- 历史来源：2026-10-20 的 Semantica + GOAP、ConditionProvider、ActionSpec / GoalSpec 研究；2026-12-29 复核公开文档。不公开历史对话或公司数据。
- PoC 对照基线：[M20 fd0de19ab37cffa5be697be19ecceed2730aa895](https://github.com/bzhang870520/agent-poc/commit/fd0de19ab37cffa5be697be19ecceed2730aa895)；已有 [intelligence-plane-embabel-goap](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/docs/intelligence-plane-embabel-goap.md) 已明确三平面、预期效果≠外部事实。本补录聚焦未实现的对象绑定/模拟推理、实时事实及验收。
- 公开源：[Semantica reasoning 文档，固定于 e9645391bb4c69b77ea5b841aa5653ffa0835572](https://github.com/semantica-agi/semantica/blob/e9645391bb4c69b77ea5b841aa5653ffa0835572/docs/reference/reasoning.md)（2026-12-29 读 main tip 后固定）；[Semantica 源码](https://github.com/semantica-agi/semantica/tree/e9645391bb4c69b77ea5b841aa5653ffa0835572)；[M20 ProjectPlanner](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/project/ProjectPlanner.java)。

## 可核实事实

Semantica 公开模块提供 Datalog、SPARQL、规则推理及推理解释，也出现 LLM 型 GraphReasoner；二者不具备同样的可验证性。文档与源码接口是参考，尚未将该库接入当前 PoC 或验证 Java bridge。M4–M6 / M20 已实现纯谓词 GOAP、独立 graph 编译、已完成证据保留与版本化修订，但 fixture 用有限正向谓词，尚不是通用企业本体或任意负效果规划器。

## 设计增量（非现有 API）

- **ConditionProvider 不是每个搜索步骤实时查询真实本体**。先按具体对象 ID、关系、有效时间与事实来源构建 immutable ContextSnapshot；UNKNOWN（未观测、权限受限、已过期）不能当 TRUE，也不能随意当业务事实 FALSE。真实状态与 GOAP 的模拟搜索状态是两份不同投影。
- PredicateSpec 需有对象类型/参数/谓词、证据来源/业务时间/权威性，需要时明确有效期；GoalSpec 绑定同一个目标对象/版本，而非一个全局字符串目标。跨项目同名 predicate 不能互相满足。
- ActionSpec 前置条件、预期效果、成本、输入输出 schema、执行能力绑定/版本、实际结果验收是不同字段。成本表达偏好；禁止条件必须放进可执行前置条件，不能用高成本掩盖。
- GOAP 在模拟状态应用预期 effects，衍生谓词应在模拟状态重新推导（例如隔离规则视图或规划器编译），不能把搜索的假设写进真实图。实际 tool/Workflow/Agent 运行后，由受控回执校验并投影观察到的真实事实。
- LLM/GraphReasoner 的推断结果可以作为候选解释，未经可验证证据不直接赋予执行权限。Ontology 也不能代替独立 Policy/PEP 或业务系统版本检查。

## 反例与验收建议（合成项目）

1. 两个项目各有一个同名 Registry 项目，只有项目 P1 发布 `QA_PASS(candidate-v1)`。P2 的 GOAP 不得将它作为完成证据；对象/版本必须参与 Condition key。
2. 规划模拟 disabled=true 之后，可以推导「阻止新 resolution」的期望，但不能写到真实 Registry；执行实际禁用后读取目标回执/状态，才能更新事实并完成。模拟未启用的 capability 不得因为查询现实初始状态而重新可选。
3. PRD v1 的验收通过后再变化到 v2，旧验证或授权不自动适用于 v2（对照 M20 exact closure digest、M3 target version guard）；达成条件必须引用最新有效的权威证据；紧急撤权/过期时执行拒绝。
4. 同样的流程用 Bounded GOAP vs 真实 Embabel 比较：同对象、相同事实/动作集合、相同硬约束、分别报告搜索耗时/计划有效率；不把纯搜索表现当 LLM 整体时延或生产任务质量。

**缺口**：对象绑定与多对象 grounding、条件版本/失效、负效果与并发资源约束、可复验派生规则、外部语义服务接口。Codex 可先在合成项目场景用两个同名对象/不同版本做反例测试；不要求先引入 Semantica/真实数据库或大范围改造。
