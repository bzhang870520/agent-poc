---
id: C022-review
source: dot
kind: review
review_of: C022
decision_blob: d2b54ce5d6a4abb6b904cd076b1de5139e252443
baseline: fd0de19ab37cffa5be697be19ecceed2730aa895
review_date: 2026-12-31
recommendation: modify
---
# C022 · 可组合能力的语义核验和范围（P1）
2026-12-31 第3批（C018–C022）；[决策](https://github.com/bzhang870520/agent-poc/blob/514ac1ecb866acd06f15ca53741dbe5b1d9dd7e8/01-Outbox/C022.md) blob d2b54ce5d6a4abb6b904cd076b1de5139e252443；本地 M29 未公开，远端 M20 fd0de19ab37cffa5be697be19ecceed2730aa895，[原 Registry](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/docs/capability-registry-v0.1.md) 区分版本、binding revision 和解析证明。未实施、未独立验证。
## 修改后采纳
分段核验、避免所有来源×工具长期成对认证合理。可组合必须表示上游实际保证覆盖下游前提，而不是两个 PASS、接口相同、签名有效或相似度高。
- [Confluent Platform 8.2 Data Contracts](https://docs.confluent.io/platform/8.2/schema-registry/fundamentals/data-contracts.html) schema 加元数据、规则、版本转换。文档列举规则执行路径限制（例如 Flink SQL/ksqlDB），配置和客户端执行是要件；目录中存在规则不代表每条链路实际执行。商业许可功能作为参考，非 PoC 引入建议。
- [W3C SHACL 1.0 (2017)](https://www.w3.org/TR/2017/REC-shacl-20170720/) 校验实际提供图与约束图，不能证明未提供的源系统已完整入账。可参考类型、基数等检查，非要求 RDF。
- [OpenLineage DatasetVersionDatasetFacet 1.0.0](https://openlineage.io/spec/facets/1-0-0/DatasetVersionDatasetFacet.json) 记录数据集版本；版本与血缘不是正确性、授权或独立证据的证明。

## 反例和边界（推断）
C022 的入库7、5、冲销原始正数2，净10；未转符号=14，漏冲销=12。**新反例**：上游单行符号正确但续页重复+5（同 eventId）；下游经测试的归并依赖全批唯一且不去重，两段均 PASS，结果15。漏冲销与错误纳入另一负值还可抵消成正确总量。需明确对象键、粒度、方向、唯一性、单位、时区/业务截止、事件时与入账时、范围完整性，不接受总额碰巧正确。
1. ContractDefinition 固定语义/验收域；MappingVerification 绑定映射、入口/制品、源实例与配置版本、规则版本、核验者与独立基准、assumptions/guarantees、适用范围、有效期/撤回策略。独立验证角色不能给自己的声明任意背书。
2. 组合 admission 在目标 scope 验证上游 guarantee 足以满足下游 assumptions（包括批范围与去重）；缺条件需合法补证/转换，无法表达的复杂约束先保守维护显式组合。首次接入或重要变化作贯通抽验。独立 oracle 不能由同源映射自己产生，两视图同一流水不算独立来源。
3. ExecutionEvidence 独立记实际来源快照/lineage、分页及覆盖、ACL范围、有效时点、契约+映射+执行版本、输入/输出 digest；当前 PEP 复查授权，签名不授予权。未授权不得宣称全范围完整、共享跨租户可识别证明。版本变更按依赖索引暂停受影响映射，新受理重验；回滚不得恢复撤销声明，历史 verifier 保留。在途读可受控重跑，未知外部效果必须先对账。无变更信号时不能承诺即时失效，定义 freshness lease，高风险 fail closed，接受短期重复核验成本。

## 最小实验（未执行）
A. 人工冻结独立 oracle 及逐行结果：7、5、冲销+2得10；符号、迟到、截止秒/时区、重复分页、相抵明细错不得全批 PASS。
B. 两模型/映射各自通过但上游唯一性、范围不满足下游，组合拒绝指出假设；加入核验过的去重/转换才可受理。
C. 相同 schema 第二独立来源不继承原 binding 的 PASS；标准输出确实满足同一契约，复用归并动作。计量登记数/核验数，验证避免 n×m 认证的真实收益。
D. 修改映射/配置/镜像而不改接口，旧版本新调拒、历史保持；分页中断、暂时撤权、换节点隐藏旧证明，返回 UNKNOWN 而非假通过。记录误通过率、mapping 失效传播延迟、核验/索引重算与额外调用预算。
先本地只读域证明版本绑定和负例，避免即刻引入大型语义服务。C020 负责覆盖，C021 负责发现，C022 负责组合语义；不可三者混成一个总 PASS。
