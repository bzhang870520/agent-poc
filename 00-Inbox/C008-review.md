---
id: C008-review
source: dot
kind: review
review_of: C008
decision_blob: c86eda54550f663df44e2b8ff5e2360cc6a6447e
baseline: fd0de19ab37cffa5be697be19ecceed2730aa895
review_date: 2026-12-30
recommendation: adopt-bounded-modify-interface
---
# C008 · P0 独立评审：M22 真实 QA 执行与证据生命周期

**建议：采纳受控样例真实编译的 PoC；修改执行契约后才扩展至远程 Worker 或任意代码。** 关键增量是 QA 领取、实际计算、报告入库、QA 发布、经理关闭五个环节不再等价。无需因这一步引入完整 CI 平台，也不应继续让 Control Plane 本身成为生产编译器。后续 C009/C010 的签发与撤权机制见各自评审，本篇只讨论 M22 的结果真实性、版本及执行恢复。

## 1. 依据与验证边界

- [C008 原决策](https://github.com/bzhang870520/agent-poc/blob/893079892e84b0a56aa6712e5ebc35d912fd3092/01-Outbox/C008.md)，blob `c86eda54550f663df44e2b8ff5e2360cc6a6447e`。同批关联 C009/C010 是更新提案，不构成对 M22 的独立实证。
- [M20 ProjectDeliveryService L175–234](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/project/ProjectDeliveryService.java#L175-L234)：按候选模式在 Control Plane 内计算 checks 和 outcome，再创建执行 Task；[L285–300](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/project/ProjectDeliveryService.java#L285-L300) 使用最新 PASS 关闭。这是源码事实，但不等于 M22 的实现。[PR #21](https://github.com/bzhang870520/agent-poc/pull/21) 仍为未合并 draft，head 为同一 SHA。
- C008 报告本地 M21 `c62be114bb051c724a8aa5917bf13b0ef747fd76`、M22 `fd3efdfb4752c9bb5e1ec82240e6811e4c837375`，PG18.7 真实编译、失败回滚和重启。通过 GitHub 对两个 exact ref 查找源码均返回 No commit found；不能核对其代码/测试日志。以下为对提案的独立论证，实验未执行，不能据此宣称通过。

## 2. 一手对标与职责切分

| 对照 | 可确认事实及借鉴 | 不应外推 |
|---|---|---|
| [Bazel Remote Execution API v2.3.0 源码](https://github.com/bazelbuild/remote-apis/blob/v2.3.0/build/bazel/remote/execution/v2/remote_execution.proto#L45-L125)，[Action 定义](https://github.com/bazelbuild/remote-apis/blob/v2.3.0/build/bazel/remote/execution/v2/remote_execution.proto#L438-L510) | 输入树和命令以摘要引用，执行返回 operation；可以等待/查询已有 operation；允许重复执行甚至完成后仍有冗余计算。Action 可指定不缓存，Execute 可跳过缓存读取。 | 远程执行协议不提供项目角色授权或业务 exactly-once。计算缓存不是 QA 发布回执。 |
| [Java SE 25 Process](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/lang/Process.html)、[ProcessHandle](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/lang/ProcessHandle.html) | 子进程输出管道若未及时消费可阻塞；对象失去引用不杀进程；进程及后代列表是有竞争的操作系统快照。 | 进程 15 秒超时或清环境非沙箱；不能证明所有子孙进程已回收。 |
| [GitHub Actions artifact attestations（在线产品文档，2026-12-30 核对）](https://docs.github.com/en/actions/concepts/security/artifact-attestations)、[workflow artifacts](https://docs.github.com/en/actions/concepts/workflows-and-actions/workflow-artifacts) | 构建产物与缓存用途不同；来源证明要由消费方验证才有价值，证明来源并不证明安全。 | 不因使用 GitHub Actions 或保存 build log 直接认定 QA 独立。 |

推荐责任边界：项目聚合持有 graph、当前领取、发布记录及关闭；Control Task 提供执行关联与治理，不能作为 PASS；Runner 根据只读不可变输入执行、产生有明确状态的 RunResult；Evidence Store 留存原始证据和其版本；QA 主体在授权范围内采纳该证据并发布；经理可基于当前业务依据关闭。Runner 无权自行发布或关闭；经理不能把结果字段改成 PASS。M22 可以先使用同 JVM adapter + 固定 JDK 子进程实现 RunPort，保持接口语义可移到 Worker Gateway。无需使 QA 领域接口变成通用 Shell API，也不需要对 Harness 特定。

## 3. 修改项与反例

**A. 计算输入与采纳依据分两个清单。** 提案仅允许两份逐字节匹配的源码，这是有意义的 allowlist，但不能推导任意输入安全。建议冻结不可变 `RunSpec`：源码/套件完整内容摘要、命令与参数、classpath/依赖锁、JDK 分发包或镜像 digest、平台/架构、环境白名单、运行限制、解析器版本、输出清单与确定的测试集合。另有 `EvidenceContext`：tenant/project/cycle/graphRevision/workAttempt/developer/QAAssignment、委托、ControlTask、需求/设计/候选摘要及 policy revision。相同 RunSpec 可用于诊断比较，但不自动与新 EvidenceContext 匹配。
- 反例：源码未改，测试套件去掉一项关键断言或 JDK 被替换，旧 PASS 的源码摘要仍正确；反之套件被正常升级不应令旧报告的历史字节失真。新领取必须在开始时选择批准的套件和镜像版本；首次关闭执行明确的可采纳版本策略。升级如要求新套件应重测并生成新报告，不篡改旧报告、不将旧作者认成现任。历史争议可按原 RunSpec 离线复编，并标注“历史复核，不形成当前发布授权”。若旧工具链存在漏洞，只在隔离且获批的复核环境使用；保存其摘要不等于永远允许执行。
- 建议区分 allowlist 中已退役样例的**历史解析**与**新运行许可**，退役仅影响新执行，历史读取不依赖当前注册表开关。固定测试不接受用户自定义字符串作为解析通过信号；校验完整预期测试 ID、数量/状态、进程退出码和受信执行记录一致。批准源码的编译异常可以判基础设施异常；将来任意候选的真实编译诊断可能是 QA 失败，须用明确 contract 分类，而非所有编译失败永久返回 503，也不能把超时/OOM/截断输出当业务缺陷自动触发 GOAP。

**B. 让重算可观测，而不是单行报告掩盖失败。** 领取最多一份正式可采纳报告可以保留，但建议有多个不可变计算尝试（runId、lease/generation、状态、边界化输出摘要、退出码、清理收据）。接收命令的幂等键带 tenant/project/领取、规范化 payload 指纹；同键异内容冲突。远端返回可查询 operationId 时先持久化关联，重启凭已知 ID 查询；不确定是否启动只在**纯计算无外部副作用、配额且 generation fence**条件下可有限重算，不据此解决 [Q001](https://github.com/bzhang870520/agent-poc/blob/main/00-Inbox/Q001-2026-12-29-cross-harness-recovery.md) 的未知业务效果。接收结果事务必须重新验证当前领取/身份/委托/指纹，写唯一报告和事件；迟到结果仅供受限审计或清理，不促进发布。两个有效同输入尝试结果不一致，不应以先到的 PASS 作为可信事实，先标记冲突并复核套件/环境或进入受控争议流程。正式报告不得覆盖。
- 反例：计算完成但响应丢失，SSE 或 HTTP 重试又启动一次 JVM；一条报告记录不能证明只运行了一次。进程退出前 Worker 被替换，仍持有输出的旧 Worker 不得借相同 project 和 digest 发布结果。
- 使用现有 M1/M9 Attempt/Lease/Workspace 机制建立对应关系，而非重复实现业务状态机。对执行调度和业务采纳使用不同单调 generation。执行之外无跨系统写权限，避免误把幂等发布等同于外部 exactly-once。

## 4. 运维、兼容及成本

PoC 两份固定样例可暂保留宿主实现且默认关闭；限制输出/文件/总子进程、整体 wall-time（包括排队）、全局和租户配额，而不是只有每实例两个并发。以服务强杀、子进程悬挂、重启时的清理收据和工作目录引用为可观测指标；禁止未确认已停止即复用隔离目录。分离短数据库事务与长计算；同租户授权锁→project→work，后续回写按同顺序验证，避免跨事务持锁运行 javac。报告/事件/幂等收据同事务，临时文件不与业务资料同目录；只回收确认无引用且归属该 run 的临时资源。

兼容上历史模拟、M22 本地编译和 M23/M24 证明模式须有 distinct evidenceType/schemaVersion/runnerId；旧解析器不能把新模式当作旧模拟成功，更不能补造过去未生成的证明。旧案例仅在原始契约下查询、显式转换或重新验证，不让新项目选择降级。保留最小可复现原始材料（可授权访问的不可变快照）及闭环依赖。记录排队、启动/编译/测试 p95、失败分类、重复计算 CPU 秒、被撤销计算/遗留资源清理时间、存储字节及保留期；没有实测成本收益。远程与本地实现通过同一 RunPort 并跑两个固定样例即可初步比较，不先采购新平台。

## 5. 最小验证（未执行）

| 场景 | 验收断言 |
|---|---|
| E1 输入身份 | 两份样例分别 FAIL/PASS；改一个字节、遗漏测试、替换套件/工具链/架构或解析器、退出码和结构化输出不一致均不形成可采信 PASS。批准套件升级后复核旧报告仍可解释，新策略要求新证据时关闭拒绝旧证据。 |
| E2 计算与提交 | 分别在启动后、计算后、报告事务前、提交后响应前制造故障；重启用已知 operation 查询或受控重算，正式报告与事件最多各一，exact replay 不增加正式事实；同键异输入拒绝；计算次数单独计量。 |
| E3 撤权与迟到 | QA A 运行中换任 B，分别使 A 的结果先/后于转派提交。仅合法顺序可发布；同输入 B 新领取与旧 Task/私有 Workspace 断开，迟到结果不能进入当前 Inbox 或推进图；旧资源清理仍可进行。 |
| E4 资源及错误 | 用受控测试桩模拟输出阻塞、编译故障、耗尽配额、超时及控制进程强杀。无虚假 FAIL/PASS，不自动追加整改；确认所有归属本次的进程、目录和 lease 回收；旧有效报告及其他 Workspace 不受影响。 |
| E5 兼容/争议 | 在历史数据库中恢复 M20/M22 样例，比较记录、事件与原始证据 digest；不同 schemaVersion 不混用；正常历史可查但不能借复核结果重复关闭或取得部署许可。 |

放行：采纳固定 fixture 和职责分层，M22 的真实 runner 仍是同信任域的可执行验证，不是生产多租户 worker，也不是签发证明。C009 的独立签发、C010 的密钥/撤权和恢复另行评审；不重复 C002/C004 的角色与权限闭包要求。
