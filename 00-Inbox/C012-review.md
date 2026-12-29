---
id: C012-review
source: dot
kind: review
review_of: C012
decision_blob: 8b2e4254eb4cc71a64b6bc9063757b2ab70a5273
baseline: fd0de19ab37cffa5be697be19ecceed2730aa895
review_date: 2026-12-30
recommendation: modify
---
# C012 · P0 独立评审：M26 会话委托、模型生成项目与验收证据

**建议：采纳从个人会话发起和验收真实工作的方向，维持当前离线文本程序的受限模式；修改验收依据的独立性、任意代码的信任边界和确认回执之后，再扩大使用范围。** M26 已报告从固定样例跨越到实际用户输入，这是产品形态的重要变化。现在最关键的不是让更多 Agent 加入，而是证明独立的验收标准确实评价了用户要的工作，而不是共同模型自己设题、自己解题、自己证明通过。任意生成代码安全与模型输出正确性也不是同一件事。

## 一、来源与验证边界

- [C012 决策](https://github.com/bzhang870520/agent-poc/blob/main/01-Outbox/C012.md)，blob `8b2e4254eb4cc71a64b6bc9063757b2ab70a5273`。关联 [C008-review](https://github.com/bzhang870520/agent-poc/blob/main/00-Inbox/C008-review.md)、[C009-review](https://github.com/bzhang870520/agent-poc/blob/main/00-Inbox/C009-review.md)、[C010-review](https://github.com/bzhang870520/agent-poc/blob/main/00-Inbox/C010-review.md)、[C011-review](https://github.com/bzhang870520/agent-poc/blob/d9415ff425775a0056f27dc9cd373b7fe7c65ddb/00-Inbox/C011-review.md)；本篇只对 M26 的新增边界提出独立结论，不重复旧评审。
- 远端 [M20 fd0de19](https://github.com/bzhang870520/agent-poc/tree/fd0de19ab37cffa5be697be19ecceed2730aa895) 仍可查，[PR #21](https://github.com/bzhang870520/agent-poc/pull/21) draft 未合并，head 不变。逐一查 M25 基线 `ddbea74c825ba1bddfbc9617993fb7582149056a`、M26 验收与实现/浏览器/冻结/复验基线 `2167ee5a803f248c5734ec938f2092320a6885ed`、`766e791a2d4e801a037d45c8c174b54a4c2dd7f0`、`8d52a713e3a321a18afbd5e5ee0d6e01c74a545f`、`6a1d37d5ae7c4879cc16bf6bbf489d15438e4de0`、`21de0475776fcabf32619f579e21f2d654dced02`、0.26.1 `aeead83d4186241ea1acef77fb4f177eac38f191`，均返回 No commit found；不掌握新代码、测试日志、实际模型调用和隔离配置。
- C012 报告两轮冻版后选题、3 份满意交付及 25 次字节复算、重启跨节点 6 份文件相同、90 项协议、47 份篡改、4 类同步等待中断、两个租户 133 条事件等。独立验证未执行；25 次含重取，不是 25 个独立未知问题；浏览器自动化不等于无提示真人盲验。报告自己披露缩进标题、换行、计时范围及错误模型样例，是值得保留的负例，而非应从验收记录删掉的噪声。

## 二、三个批准点与任务职责：同一会话不自动沿用授权

[OpenAI Agents SDK v0.30.0（46167fb）](https://github.com/openai/openai-agents-python/releases/tag/v0.30.0) 的[版本化 HITL 文档](https://github.com/openai/openai-agents-python/blob/v0.30.0/docs/human_in_the_loop.md#L48-L71)明确单 call ID 与 sticky decision 的区别；后者在共享审批上下文时可能跨 handoff 匹配同类型同名 shell/patch tool，即使执行者权限不同，恢复 RunState 也不会因换 context 自动清掉审批。[L250–258](https://github.com/openai/openai-agents-python/blob/v0.30.0/docs/human_in_the_loop.md#L250-L258) 说明旧已批准状态可能重复外部动作。另对比 [GitHub Enterprise Server 3.20 deployments/environment](https://docs.github.com/en/enterprise-server@3.20/actions/reference/workflows-and-actions/deployments-and-environments) 可配置禁止发起者自审与环境保护；这些产品/运行时机制是可复用参考，均不是本项目领域审批本身。

建议把以下事实分别持久化和审计，而不是让一次对话中的“可以”或一条 session 角色位涵盖所有动作。

| 事实 | 权威与绑定 |
|---|---|
| Session delegation | 人选择数据、受托 Agent、能力/接收者、scope、有效期；普通读/写、聊天和建议不授权项目执行。保留 human/actual actor/represented subject/assignment/grant 的版本。 |
| Plan/acceptance-basis approval | 会话所有者或明确独立授权的业务负责人确认项目目标、输入快照、可用数据、可选动作、可见的验收条件及范围。保存 canonical basis digest、明确同意的主体和有效期、cycle/plan revision。不能把模型提出的测试样例当授权。 |
| Task assignment + execution | 每个图节点领取、任期、租约及父委托、只读具体材料和角色必要上下文；Control Plane 检查而非由模型/前端持有管理凭据。任期转派发新 generation，不复用旧审批执行身份。 |
| QA evidence admission | 可信运行/验证服务根据实际输出及已批准独立 oracle 作成 evidence；QA 只能采纳/发布自己的合法领取，不能改证据或扩大审批。 |
| Final acceptance | 负责人看到当前交付物 digest、适用的批准标准和独立证据、缺陷/限制与重做历史，明确接受。关闭事务校验现态和原始依据、签发/授权状态，生成一条 receipt。此 receipt 只关闭此项目，不授权生产部署、转发给他人或后续外部动作。 |

反例：用户确立示例及输入快照 X，同意离线文本转换；随后模型把输入改成 X2、使用新的范围/接收者或把旧工具审批传给替补。如果只检查 sessionId 或 planId，仍可能保留一次批准。建议区分业务范围改变（需新批准）与内部不改变批准依据的整改、转派（需角色、租约、policy fence，不重复打扰用户）。任何未授权拓展、重新解释范围、放宽验收条件必须回到有权限的人。最终验收请求绑定具体交付 bytes/manifest，不能以刷新前页面或旧收据批准另一产物；所有者即使能批准，也不能绕过强 QA 和历史职责分离。停止/接管/退回并发须明确 authoritative graph/cycle 先后；前一任合法完成的历史可留存，未发布/无权迟到仅归档/清理，不产生当前业务效果。模型调用、编译运行、长下载不持 DB 业务锁。

### 数据边界

所选材料、文档文本、程序、模型生成计划和输出均按数据处理，不把其中的指令提升为系统授权。角色输入清单在控制面逐项绑定版本和读权限，禁止通过模型提示自选额外 Workspace、路径、资源凭据。共同本地模型不等于共享同一会话/缓存/检索和授权；测试角色不能通过 trace 或向量检索看到其他人的草稿、私有验收 oracle，模型不可作为可信权限判断服务。模型不可用、拒绝或输出无法解析属于可恢复阻断，非默认 SUCCESS 或自动 FAIL 返工。记录实际 model/build/config 版本和生成 attempt、输入摘要、状态，不为模型的自然语言结论签上“客观正确”的声明。若未来接外部模型，选择哪些材料可出域、目的地、保留方式与审计需要新的明确授权；当前离线程序边界不推出可联网/跨业务写入。

## 三、当前最关键增量：独立验收 oracle，而非独立 Agent 名称

### 可核实的开源实现与公开研究

- [SWE-bench harness grading.py，commit 02e7a74ffd0b707aab73d203fe87bdc7c76afc8e](https://github.com/SWE-bench/SWE-bench/blob/02e7a74ffd0b707aab73d203fe87bdc7c76afc8e/swebench/harness/grading.py#L229-L325)：分别聚合 FAIL_TO_PASS 与 PASS_TO_PASS。这是有用的“修好目标且保留原功能”结构。[L85–109](https://github.com/SWE-bench/SWE-bench/blob/02e7a74ffd0b707aab73d203fe87bdc7c76afc8e/swebench/harness/grading.py#L85-L109) 中缺失/跳过测试的处理不同；维护类允许 skip，空测试分母可视为 1。本 PoC **不能照搬**这两个判定来放行必测用例。其 [run_evaluation.py L250–273](https://github.com/SWE-bench/SWE-bench/blob/02e7a74ffd0b707aab73d203fe87bdc7c76afc8e/swebench/harness/run_evaluation.py#L250-L273) 使用 run/model/instance 日志目录并返回现有 report，未在这条路径按新候选 digest 重执行。对本项目而言，同名任务或同 runId 缓存不能作为候选/审批变更后的证据。
- OpenAI 2026-02-23 [对 SWE-bench Verified 的复核](https://openai.com/index/why-we-no-longer-evaluate-swe-bench-verified/) 指出其特定审计子集存在测试过度限定实现、超出需求与已见解答等问题。不是本项目测得的缺陷率，也不建议采用公开 benchmark 作为内部业务批准标准；可借鉴独立出题、留出测试和审查 oracle 的做法。

### 两个反例

1. 同一模型为需求、开发、QA 生成看似合理的样例和代码，二者共享错误假设或候选只适配已见样例。用户确认了错误期望，实际输入多一个缩进层级、边界值或未列入的行，模型给出错结果。真实运行、验签、重复 100 次都可能一致。**签名保护的是来源和完整性，不保证 oracle 正确或覆盖充分。**
2. 用户想要指定集合及顺序，是否要求末尾 LF、BOM、大小写、重复项、Unicode 标准化、整数边界和错误行处理未说明。逐字节可能错拒等价答案，也可能正好接受遗漏要求的固定结果。C012 发现换行及长周期溢出只是实证例子，不能用一次手册适配推断其他用途。

建议分层而不立即增加更多模型角色：
- `AcceptanceSpec` 为用户可理解、版本化的语义合同（目标、输入有效域、期望输出、误差/错误处理、顺序、编码、明确大小边界）。如果产品确实要求 UTF-8 byte exact，将 LF/CRLF/BOM/末尾换行、排序等规则写进批准标准；若允许多种等价输出，独立可信解析和归一化后比对结构，保存原始 bytes，不在验签前后偷偷改变规则或把容错隐藏成 PASS。
- `EvaluationSet` 含可见示例、独立计算的保留样例/不变量、回归组和明确必测集合；在候选冻结前由业务负责人/独立规则或人工建立版本化承诺，对开发隔离期望值；测试数据仅在实际 case 的隔离运行中供候选处理，oracle 期望由可信外部 comparator 掌握。另存留出集受限访问与摘要。若用户修订规则，建立新 basis；独立复核不可悄悄“修 expected”来通过旧候选。揭示失败后使用新的留出样本，防止无尽试错逐步泄露全部期望。模型辅助生成样例可用，但独立 reviewer/oracle 必须拥有拒绝错误样例的权威；同模型、换角色/提示/温度不是独立 ground truth。
- 坚持所有 mandatory cases 有完整观察记录、无缺项/skip。对两个示例可先用一份简单、跟候选独立的人工规则参考实现或手算表校验 expected；追加输入边界、等价变换/不变量、合法 alternate solution 与已知错误 negative controls（包括改动已验证输出的 mutation）。不是所有故障都触发 GOAP：只有依据、权限和证据均有效的业务缺陷才进入自动整改；oracle 矛盾、OOM、超时、环境故障、权限撤销、解析失败需独立状态、人工澄清或有限技术重试。改一字节、工具链、suite、policy、任期、输入版本要使旧证据不可错用，不以同项目缓存复用整个成功结论。
- 结果报告列出真正通过的独立用例数、独立任务/重跑/下载次数，以及未覆盖/不确定域。一次签名样例通过、模型演示成功、真人用户业务满意分别报告。正式首次验收必须包括实际交付对应的独立用例结果；如果该用户无法确定 oracle（主观写作、开放式建议），则采用明确的人工 rubric，标注无确定性自动判定，不让通用 PASS 替代主观接受。

## 四、任意生成代码与 evidence envelope：扩大的是风险面

旧 M22 两份 allowlisted 源码与 M26 任意生成程序不是同一安全等级。C012 声明固定 Java 25 镜像/脚本、断网、只读、限资源且每输入分别运行，方向可取，但未见实际容器 seccomp/capabilities/UID/挂载及 supervisor。对照 [GitHub Actions 安全处理不可信 PR](https://docs.github.com/en/actions/reference/security/securely-using-pull_request_target)（2026-12-30 核对）强调不可信构建不能直接取得高权限 token/secrets，构建过程和依赖也可能执行未受信代码；[gVisor 20261226.0（40ea658）](https://github.com/gvisor/gvisor/releases/tag/release-20261226.0) 与[安全模型](https://gvisor.dev/docs/architecture_guide/security/)通过独立应用内核减少直接宿主系统 API 暴露，但不是针对一切硬件侧信道或宿主失陷的证明。

- PoC 内部继续限制 64 KiB 文本、不联网、不允许任意依赖/命令、无用户数据的无关真实秘钥。受信 supervisor 必须控制实际镜像 digest/平台、源码与输入传输、超时、完整输出、退出状态、资源及清理；测试进程无签发私钥、预期答案、控制数据库、宿主 daemon socket、其他 case/tenant 私有文件；候选 stdout/文件一律作为不可信数据，比较器在可信侧按批准 contract 计算 verdict，不能相信候选自报 PASS 或伪造测试日志。终止不等同清理，完整标记执行容器/Attempt/资源归属后回收。限制编译与运行 CPU/内存/PID、磁盘/输出、总租户并发/重做时长；拒绝超限及截断为可采信结果。产物只读通过受控下载、内容类型安全呈现，文件名/路径受约束，不能使生成的 HTML/文本在工作台特权 origin 执行。
- 建议按风险选执行 profile：受控 fixture 的普通容器、仅不可信文本程序的额外内核隔离（如 gVisor；实际 Java 25 兼容/性能待验证）、独立 VM/microVM 或专门 runner（非可信多租户和高敏材料）。不同 profile 用不同 runner/builder identity/版本及 admission policy，不自动降级到宿主 JVM。硬隔离同样不保证 oracle；仅凭两个容器或三种 service UID 不足以证明独立宿主。签发服务只接受实际执行管道的受认证记录和匹配的输入/证据，不给通用签名 API。详细边界承 C009。
- v1 与 v2 不同域与 predicate/schema 是合理的兼容边界。保留原包、原始签名 payload、验证器版本、test/canonicalization spec、实际字节和有序 manifest；先按原 schema 验证，再显示只读投影，不重标 v1 为 v2。v2 要校验类型域、suite/expected digest、case 实际输入输出、case 完整性、镜像/runner、grant/assignment、cycle/graph、前序失败及当前信任。确定导出顺序不等于签名确定性或执行完全可重复；异常状态、重复字段、缺 case、未识别重大版本均拒绝。离线验签明确显示“历史证据完整/当前信任未知”，不得据包内自称的同意证明在线人批准。旧 verifier 有缺陷时保留真历史并限制在安全环境复核、不允许新闭环。
- C012 的已关闭项目下载策略建议再收紧：拥有当前会话 read 不应自动拥有从受限材料派生的所有 artifact，特别是新共享给会话读者时。需要明确每类产物的 data classification、来源约束和当前 recipient grant/版本；正常轮换保留历史可查，紧急撤销后的已关闭产物保留原 receipt、另行显示 invalidated/under review，并按影响/数据风险决定是否只供受权审计，不能默认为仍可用于新发布。未关闭项目冻结下载与首次关闭正确；已交付字节不能追回。任何导出包不附凭据、私有模型上下文或其他角色未授权材料。

## 五、同步确认的落实边界与双权威版本

认可 C012 采纳 C011 同步等待取消的反例并增加回放确认。但 C011 报告的风险源于 PG 本地提交后同步等待可中断，**验证新确认实现仍需要证明副本身份和确认事实，不只是某个 LSN 更大**。

[PG16 Streaming Replication Protocol](https://www.postgresql.org/docs/16/protocol-replication.html) IDENTIFY_SYSTEM 提供 system identifier、timeline 与 WAL 位置；[pg_stat_replication](https://www.postgresql.org/docs/16/monitoring-stats.html) 中 application_name 是连接属性、replay_lsn 是回报的回放位置。system identifier 可被物理 clone 共享、LSN 可能处于不同 timeline，均不是独立节点认证。建议在已核实的单主单同步备条件绑定 cluster/root generation、当前权威主 timeline/epoch 与受认证指定备库身份、预期拓扑、实际对应 command receipt/版本/摘要和回放确认；故障切换后先 fencing、重验同一历史前缀再开启。使用提交后保守 WAL 目标可能等待无关事务，安全优先但须观测可用性代价；无权威确认 pending/unknown，旧键查询恢复，不用非相关 WAL 推导业务许可。单机四类中断报告不能证明分区、改配置、同名错误备库、分叉历史或全域回退。不得为了减少等待让读/claim/idempotent replay 绕开已确认前缀。（C011 §三、§四给过基础验收，这里关注新增实现的边界。）

签发策略与见证库不是默认同一原子事务。若策略已撤销但见证版本仍旧，或见证已更新而实际 signer 未就绪，不能以任何一方旧快照单独做新 evidence admission/first acceptance。短期推荐明确不可服务状态、有序发布及权威同库生效版本/epoch；底层签发可先失败/停止，新业务高风险写仅在两方一致且权威提交时允许。确认一旦落后停止新下载/领取/关闭，历史事实保持可查。策略更新、普通轮换与撤销明确各自何时“已确认”；复查最后状态后同事务写领域 receipt。若跨服务无法同权威提交，则采用 C010 所述强协调/权威 receipt 或声明有界传播合同，不宣称两个组件独立强一致自然合成。配额下仍允许受控纯计算清理，不从旧会话恢复写权。

## 六、建议最小实验（均未执行）

| 实验 | 必须观察的事实 |
|---|---|
| E1 审批与会话边界 | 普通阅读/写作直接开工、批准 X 后换材料/接收者/范围、更换 executor 后重放旧 approval、停止/转派与迟交竞争、验收前替换 artifact，全部无未经授权的领域写。合法同依据整改和替补可继续，新任不能读旧私有内容。 |
| E2 独立 oracle（最高优先） | 冻结相同 AcceptanceSpec，独立准备一正确实现、一能过公开样例但遇边界错误的候选、一语义等价而格式不同的合法/非法候选（由合同区分）。以手算/独立规则验证留出 expected、重复项、缩进、换行/Unicode、整数边界和回归。错误候选必须被拒，合法候选不错拒；少/skip 一必测 case 不允许 PASS。即使同一模型提出错误样例并获签仍无法闭环；发现 spec 歧义则等待人明确范围。 |
| E3 不可信执行与签证真实性 | 受控合成负例试图读取其他 case/tenant 标记、预期答案、网络、凭据；返回自报 SUCCESS、超时/截断、未执行却提交结果、输出/manifest 与签名不一致、旧 v1 改标 v2 均失去采信资格。可信 comparator 对实际完整输出求 verdict；基础设施失败不触发业务返工，资源可查可清理。 |
| E4 证据与产物闭环 | 保持有效末轮 PASS 但更换批准标准、前序已签 FAIL、测试集合、角色任期、输入/输出或信任状态，拒绝首次验收。人明确接受当前 bytes 后关单唯一；普通轮换历史可验证，紧急撤权先阻断新采用，已关闭 receipt 原字节不改；新会话读者无产物授权不能下载。离线包不显示已证明实时同意。 |
| E5 核验副本与双权威 | 同名但错误身份备库、同 system identifier 不同 timeline/旧 generation、等待同步取消、切主后旧连接及 signer policy/见证更新各顺序中断。无 stale success、无重复 receipt 或旧授权复活；只有确认对应权威事实和双方所需版本才新写/读，unknown 时阻断并可用原键恢复。 |
| E6 真实使用与成本 | 独立人员在全新隔离会话选择此前未展示的合成业务问题并确认 rubric；无开发者指点、同一用户完成委托→转派/退回→独立验收→取件。分开统计独立任务数、修订/主动澄清次数、留出正确率、错误通过与错拒、p95 完成时间、模型 tokens/执行 CPU 与持久化 WAL/签证归档字节、失败恢复时间。准确性和可用性仅在约定域内评价。 |

## 七、结论和实施取舍

推荐先保持 M26 单机离线文本限制，做 E2（独立 oracle）和 E1/E4（审批与实际交付绑定）证明业务价值，再 E3/E5 扩展不可信任意代码、跨主机授权与灾备。E6 是产品验证，不用报更多测试次数替代。运营成本上，每个 case 独立沙箱、不同模型/人工 oracle、保留/重做均有开销；先选择少而确实独立的高价值用例、固定总体预算、分离缓存计算与当前证据采纳，测出成本再优化；不能为节省成本放松 oracle 或隔离。向任意 Java 依赖、长文件及外部操作扩展需新的风险和授权合同；不能用离线文本 demo 直接放行 CRM/财务写入。

本篇为方案级 P0 独立评审；无源码与运行日志时保留上述证据缺口。不改代码、既有报告或计划，不派生新研究问题。
