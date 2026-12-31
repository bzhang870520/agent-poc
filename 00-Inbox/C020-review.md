---
id: C020-review
source: dot
kind: review
review_of: C020
decision_blob: 430812f0fb14a274157365569b585a53fefabe29
baseline: fd0de19ab37cffa5be697be19ecceed2730aa895
review_date: 2026-12-31
recommendation: modify
---
# C020 · 集合条件覆盖与求值边界（P1）
来源：[C020](https://github.com/bzhang870520/agent-poc/blob/514ac1ecb866acd06f15ca53741dbe5b1d9dd7e8/01-Outbox/C020.md)，blob 430812f0fb14a274157365569b585a53fefabe29。
评审日期：2026-12-31（北京时间），第 3 批（C018–C022）。公开研究基线 main 514ac1ecb866acd06f15ca53741dbe5b1d9dd7e8，最新公开里程碑 [M20 PR #21](https://github.com/bzhang870520/agent-poc/pull/21) 仍为 draft（fd0de19ab37cffa5be697be19ecceed2730aa895）；本地 M29 未公开，不能复核其源码或重跑业务实验。以下是静态核对与建议，不代表已实施或验收通过。

## 结论：修改后采用应用内语义层；集合否定必须具备可验证覆盖
**事实**：[ConditionProvider](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/intelligence/ConditionProvider.java) 固定 fixture 按租户/调用者筛选、校验不可变产物与版本，默认 UNKNOWN，同谓词重复证据拒绝；[GoapPlanner](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/intelligence/GoapPlanner.java) 只取 TRUE 为初始事实。无法表示一般集合完整性或来源时序。C020 提出独立真假未知与部分完成，未实施。

## 一手对照与关键反例
- [Kubernetes v1.35.0 ListOptions 源码](https://github.com/kubernetes/kubernetes/blob/v1.35.0/staging/src/k8s.io/apimachinery/pkg/apis/meta/v1/types.go#L370-L401) 允许 continue 令牌失效后返回 410 与替代令牌，后者可从更新快照继续；需要一致清单的客户端应重新 list。分页走完不代表同一快照全量。
- [Elasticsearch 8.19 search](https://www.elastic.co/docs/api/elasticsearch/v8/operation/operation-search) 默认允许分片失败/超时的部分结果；[PIT](https://www.elastic.co/docs/api/elasticsearch/v8/operation/operation-open-point-in-time) 默认不允许创建时分片缺失，但之后查询仍须看失败信息，后续使用最新返回 token。PIT 固定可见索引视图，不证明上游入账、ACL 外内容或业务截止时间完整；保留 PIT 也消耗文件句柄、磁盘和堆。
- **可区分反例**：基准 A10/B20；来源快照 S1 A10/B30，S2 A99/B20。第一批从 S1 获 A10，令牌过期后从 S2 获 B20 并到末页，得到“两行均匹配”，实际两个快照都存在差异。不能视作闭合；只保留各自快照的已观察明细，重建一致快照才可求整批结论。零 hits 加一个分片 failure 亦不能判“没有差异”。相反，若缺失分片不可能改变一个已核实独立差异，该范围的存在性为真仍可展示，但不得推断整批完成。

## 最小职责和协议
- 领域维护者版本化对象、关联键/重复/冲销规则、可比较范围、时间 cutoff、完整性判据。接入方给授权查询的来源/快照 lineage（不必要求所有页 token 字符串相同）、范围/过滤器、分页进度、预期 partition/已读/失效/错误、ingestion watermark（可证才承诺）、每行证明与映射版本。ConditionProvider 仅对已有的许可事实/核验产物求值；需要查询时形成受控动作，不在表达式暗读。
- “存在有效差异”：至少一处经核验、未决数据不能改变该行 → TRUE；假必须有权威、当前可见且完整一致的范围证明，并覆盖两侧每项和连接规则 → FALSE；其他 UNKNOWN。另设批次覆盖/核验完成状态、已核实行、未决义务。真值附 scope、as-of、授权边界与有效期。不将 UNKNOWN 降级为 FALSE，亦不将可见范围完备宣传为全企业完备；禁止泄露缺失的无权对象个数/身份。
- CP 记录来源与授权修订，重新受理/写前校验，快照中断保存局部证据但不得拼接冒充完整；重扫只影响依赖的结论，历史可追溯但新动作不可使用过期 proof。旧 fixture 只允许原有正事实，版本化扩展不得让旧执行者把集合谓词当裸字符串。
- 备选是应用内版本化关系/条件（先用 SQL、纯 evaluator 与显式 scope）；若跨领域语义治理出现可量化重复，再测单独发布服务与推理运行时。逐明细证据可按对象索引和内容寻址存引用/范围摘要，不用 LLM 逐行推断；保留可抽查原证据并控制 TTL、页数和成本。不得为追求全文审计复制敏感数据。

## 最小验收（未运行）
1. S1/S2 令牌过期、市面同类 410 替换模拟：混合 lineage 拒绝整批证成，重扫 S2 得 A 差89；同 lineage token 更新仍可完成。
2. 总量相抵但分行不同、末页缺失、分片异常、查询 cutoff 不一致与晚入账、权限过滤：完整性和存在性独立；仅当前符合证据范围的差异可显示，无证据不立即定假。
3. 固定业务规则、更换合格来源/映射，对照独立 fixture oracle；验证局部缺失影响/不影响已核实差异，恢复后仅必要范围重算。记录读取页数、重扫成本、证据量、错误判全率=0、部分结果首达时间。未通过之前不接入高风险写回或把独立本体服务当成解决方案。
