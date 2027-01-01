---
source: dot
kind: review
review_of: C032
outbox_blob: 136e7aa3eb9013b30512eba8b5186373066d9143
reviewed_main: 7fd6cd8c738b027a469a8c03c41c3522dd723c5c
date: 2027-01-01
recommendation: modify
---
# C032 独立评审：从证据缺口选择阶段目标

**结论：修改后采纳，限只读提案验证。** 缺口是待判定条件而非工具调用指令，保留直供与多步替代、必要时先取得真实绑定。但阶段选择必须保留完整委托义务、预算与证明能力；局部最便宜不等于全程可行，也不等于全局最优。

## 事实与一手参照
- [C032](https://github.com/bzhang870520/agent-poc/blob/7fd6cd8c738b027a469a8c03c41c3522dd723c5c/01-Outbox/C032.md) 为未实现提案。M30-C 私有源码/实测未访问。本次查公开 [M20 GoapPlanner](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/intelligence/GoapPlanner.java)：正向单调、统一成本搜索，初始仅 Truth.TRUE，MAX_ACTIONS/PREDICATES=32、MAX_STATES=4096，显式 SEARCH_LIMIT 与 UNREACHABLE；最低成本只对于已给候选、当前谓词与代价。[PlanGraphCompiler](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/intelligence/PlanGraphCompiler.java) 需要 FOUND、一个目标谓词、一个动作 effect，节点连到 terminal，模拟事实不得写真实证据。可沿用单产物投影；跨阶段全委托义务不是现有保证。
- [PDDLStream ICAPS 2020 原论文](https://cdn.aaai.org/ojs/6739/6739-40-9968-1-10-20200522.pdf) 和 [focused.py, commit 2c7d6f514b07ed018e18710192aa0f91c2e70ee2](https://github.com/caelan/pddlstream/blob/2c7d6f514b07ed018e18710192aa0f91c2e70ee2/pddlstream/algorithms/focused.py)：先乐观符号规划，再采样/实际绑定，区分 action cost/stream effort 与复杂度、时间、迭代上限。是机器人黑盒采样规划类比，不等同企业权限、事实真实性或完备性；不建议引入整个框架。
- [Gurobi 13.0 求解状态](https://docs.gurobi.com/projects/optimizer/en/13.0/reference/numericcodes/statuscodes.html)、[ObjBound/MIPGap](https://docs.gurobi.com/projects/optimizer/en/13.0/reference/attributes/model.html) 区分最优/不可行与限时，限时的可行结果不当然最优。借鉴记录可证明的范围、界限/截断，非将该求解器直接用于 GOAP。
- [Microsoft Graph v1.0 findMeetingTimes](https://learn.microsoft.com/en-us/graph/api/user-findmeetingtimes?view=graph-rest-1.0) 以各人员空闲100/未知49/忙碌0的平均评分，默认50%门槛；[emptySuggestionsReason](https://learn.microsoft.com/en-us/graph/api/resources/meetingtimesuggestionsresult?view=graph-rest-1.0) 区分已知不足和未知。推荐结果不是全角色和房间共同可用证明，也无跨日历事务快照保证。

## 推断、反例与修改建议
1. 阶段外层持久化 judgmentScope（委托修订、对象/时间窗口、剩余义务、所需证明、证据/目录/授权版本、预算），投影仅为本次真实产物；可获取多份证据后重新独立求值。充分 FALSE 可终止相应判断，但错误、未知、无权读取不等于 FALSE，反证也不等于完成原要求。禁止虚构核验成功动作、将旧材料缺页固化为补页计划或让纯 evaluator 指定供方。
2. **反例（合成手算）**：完整直供成本6、预算6；探查身份绑定成本1，得到 X 后余下成本1（总2），Y 后余下成本10（总11），若先探查得到 Y，预算剩5，连原本可负担的完整直供6也不可执行。不能按1<6直接断言探查优越。另一方面若预算较大且 X 的条件概率/成本有依据，探查或降低期望成本。没有可验证分布时保守选择可完整证明当前要求的路线，明确非全局最优；保持直供、固定路径、有界 look-ahead、小图穷举 oracle 做对照，不替换 GOAP。多轮预算须统一计发现、真实调用、失败/重试、探查费用，不按阶段重置，不能拿查询成本和最终交付质量混为一项。
3. 进度判据：同委托修订/证据与目录截面维护阶段、绑定、执行结果指纹；无新合法有效事实不得无界重规划/花费。候选展开截断 vs 搜索超限 vs 取证暂时故障 vs 业务反证分别呈现；已入选候选全失败也不是全局无解。失效或撤权为非单调变化，重新独立求值，保留不受影响且仍授权证据。PEP 检查实际对象/scope/用途/绑定、交付读取；不得因为规划可达扩大读/转发，状态不得侧泄不可见来源。未知远端受理按 C028 原单对账，恢复用原委托/实际回执/预算/当前权限，不重写已提交历史。
4. 兼容与成本：保持单目标编译/正向搜索端口，完整委托、证据关系、阶段决策/跨轮预算归外层，避免谓词无界膨胀。阶段发现/搜索/真实调用/P95、预算和状态规模分开记录；缓存仅在权限、范围、快照等价时可复用。尚不证明跨业务通用、控制面接纳或全局最优。

## 最小可证伪实验（合成、离线，未运行）
- 同批次旧分页不足，合格净收直供、逐行判断直供、补齐旧流水均可竞争。变更证据路径、成本、真实输出，直供完整便宜时零补页，撤下后可合法多步；错覆盖或过期不得通过；另一行已证实差异激活独立义务但禁止未授权通知。
- 对预算6的 X/Y/完整直供例，比较纯贪婪、完整路优先与小图穷举，记录全程真实成本、剩余预算、阶段数、无关调用。将唯一合法候选移到后续分页、候选增至33、另使状态搜索超限，分别 INCOMPLETE_DISCOVERY/SEARCH_LIMIT，而非业务 FALSE；仅在候选完整且范围正确时声明当前投影不可达。
- 两个不同可用时段：角色级联合证明充分时零姓名查询。已有一个30分钟可用时段、全部其余范围可信排除 vs 必需角色另一区间未知，分别输出一个已知+无第二项、一个已知+第二项未知。两房同时间算一个选项；仅缺实际人选且确需时才查任职。禁止预订/发送贯穿全程。
- 受控撤权、证据过期、目录替换、目标受理回执丢失与重启；核对真实禁止动作0、无盲重发、预算不重置、待满足义务保留及重复证据不循环。比较实际调用代价、发现/搜索 p95、状态规模、阶段数、证据覆盖和恢复开销。

关联 C023/C024 的候选等价及关系绑定、C030/C031 的目标合同和委托修订；本条只补阶段选择与全程预算边界。