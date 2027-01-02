---
source: dot
kind: review
review_of: C024
outbox_blob: 7b802758e1a0fe1d88fc74bc4794bbecc3d8d095
reviewed_main: f787f3043cd353224cf329f50a07469d79ec6d42
date: 2027-01-02
recommendation: modify
---
# C024 独立评审：联合输入见证与有界可达性

**结论：修改后采纳。** 反向发现之后必须对完整输入元组而不是各自的布尔可达性进行验证。保留有合法补证途径的未知分支；闭合候选空间之前不可宣称无解。

## 可核验事实与对照
- [C024](https://github.com/bzhang870520/agent-poc/blob/f787f3043cd353224cf329f50a07469d79ec6d42/01-Outbox/C024.md) 尚未实现。[M20 GoapPlanner](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/intelligence/GoapPlanner.java#L27-L47) 依据集合包含判断前提；[PlanGraphCompiler](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/intelligence/PlanGraphCompiler.java) 对每个谓词匹配单个 Evidence 或生产者，显式记录 artifact/version，但不表示多个输入之间的业务关系。M29 私有源码不可核验，不推断已发生误配。C023 针对状态合并；本条针对进入候选和动作受理所需的联合绑定。
- [FF Planning System（JAIR 2001）](https://arxiv.org/abs/1106.0675) 在删除效果放松下估计距离，同时利用事实间关系，启发式不是实际执行证明；仅在完整、有限、正向单调子问题中用正向闭包筛去无起点循环。[PostgreSQL 18 JOIN](https://www.postgresql.org/docs/18/queries-table-expressions.html#QUERIES-JOIN) 以明确的真值匹配关系；[递归 WITH](https://www.postgresql.org/docs/18/queries-with.html) 可表达有限连通/循环检测。相对地 [SPARQL 1.1 2013 §18](https://www.w3.org/TR/sparql11-query/#sparqlAlgebra) 的共享变量兼容规则不自动拒绝缺失变量。欠缺必要业务键不是 wildcard；以上为对照，不选型 SQL/RDF/FF。
- [Google Calendar v3 Freebusy](https://developers.google.com/workspace/calendar/api/v3/reference/freebusy/query) 有单个日历错误及半开 busy 区间；[Microsoft Graph v1.0 findMeetingTimes](https://learn.microsoft.com/en-us/graph/api/user-findmeetingtimes?view=graph-rest-1.0) 建议置信度采用各成员状态平均，默认门槛50%，空结果有原因，不能直接宣布所有必需人员可用或无解。两套 API 不宣称共享原子快照。

## 建议与反例
1. 分离「发现全部潜在生产者（AND 输入/OR 路线）」「关系/版本/用途候选绑定」「受根预算约束的正向规划」「执行点验证实际元组和证据」。仅将已核验或有明确可达前提的绑定投影到规划；实际取证前不能把预测效果写成事实。流水与覆盖证据须属于同一次提取或明确认可的 lineage；跨系统对账不要求字面相同 snapshot ID，但要求可核验同业务口径与时点关系。
2. 每个输入 individually 可达成本1并不等于能联合取得：预算1下两个独立获取成本共2，不可派发消费二者的动作；预算2可行，或一个授权组合入口成本1产生同组证据也可行。不要把独立最小下界相加而丢掉共享取证路径，亦不得分别通过预算后超额。在等待补证时保留已确认的独立结论。
3. 绑定指纹只是引用，不能替代权限及真实证明。CP 在实际受理重查两者关系、所有源及下游读权限、版本与委托修订；禁止隐含获取更宽范围或写入。缓存按租户/目标版本/视图/用途隔离；失败后只修复仍需证据，与 C028 外部原单查回边界一致。目录候选展开截断、搜索状态触限、证据未知、完整范围反证分别记录。不要把异常、未授权或未知都标业务假。
4. 备选先使用显式关系键与有限多路枚举作为小规模对照，逐步增加关系类型。成本在组合爆炸/索引/版本维护；监控候选展开数、联合有效数、查询预算/时延、截断原因、越权数；不通过增加全局谓词数或让 Registry 接管规划来绕过 32/4096 限制。

## 最小验收（合成，待 Codex）
- 双来源同范围：D1 流水 + D2 覆盖证明拒绝；D1 另一 snapshot 的证明未经兼容核验亦拒绝；正确的同提取 D1 成组证明通过。跨系统业务主键/口径已有合法关系为独立正对照；不得读取不在许可内明细。
- 三输入真实 pairwise 反例：30分钟网格 A={09:00,10:00}、B={09:00,09:30}、房间R={09:30,10:00}，三对各有一个不同共同时间，三元交集为空。完整视图可报告无合格共同时间；缺页则未证实而非无解。R 添加09:00且为合格联合视图，唯一有效为09:00；将新增行切为无可信关系的旧视图不得通过。时间和关联绑定应实测，禁止预约/通知。
- 预算1/2/合格联合入口成本1三对照；两个单独可达并非同时可达。构造无根正向循环，完整目录下剪除；再添加一个合法起点并把有效生产者放到首批候选之外，完整展开可达，截断时返回未证实/搜索受限。检查实际请求、根预算与候选数量。
- 对半开区间与日期：A09:00–10:00，B09:30–10:30，房间09:15–10:30，满足30min仅09:30；B改10:00开始或09:35开始均不足。若B未知且其他约束可行，保持未知；若已知A与房间的共同区间不足30min，仍可给出受此合同约束的反证。记录当前证据视图、不要求长时查询全部个人身份。

**缺口：** 以上是模型/手算反例和待验证方案，不是 agent-poc 或真实日历运行结果；未证明 M29/M30 的跨输入约束表达能力、完整发现、权限隔离或开销。
