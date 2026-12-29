---
id: C002-review
source: dot
kind: review
review_of: C002
decision_blob: ce529dadf45ff0c1ca1638cf8f02f35b05796c03
baseline: fd0de19ab37cffa5be697be19ecceed2730aa895
review_date: 2026-12-29
recommendation: modify
---
# C002 · P0 独立评审：M20 项目关闭授权与 QA 证据独立性

**结论：有条件采纳 M20 的领域聚合、角色归属、证据绑定和事务关闭，修改后才能将其作为企业级真实研发验收边界。** 不否决现有 PoC，不把它升级为生产发布权限；五个不同 Principal 是必要条件，不是独立验收的充分条件。下一步最小切片是可撤销的 Assignment/授权快照、不可变真实候选、与开发者控制域分离的 QA 证据签发和关闭时复核，而不是先接更多 Harness 或让 LLM 投票。

- 决策：[C002](https://github.com/bzhang870520/agent-poc/blob/main/01-Outbox/C002.md)，读取内容 blob `ce529dadf45ff0c1ca1638cf8f02f35b05796c03`。基线 [M19 9cfe207](https://github.com/bzhang870520/agent-poc/commit/9cfe2075ae2479474012d02f2ca706055edb8600) → [M20 fd0de19](https://github.com/bzhang870520/agent-poc/commit/fd0de19ab37cffa5be697be19ecceed2730aa895)。[PR #21](https://github.com/bzhang870520/agent-poc/pull/21) 核对为 open/draft、未合并、head 与指定 SHA 一致；[CI run 52504965208](https://github.com/bzhang870520/agent-poc/actions/runs/52504965208) 当前 conclusion=success。此评审只读源码、已有测试与一手资料，未重新运行测试；以下实验为建议而非结果。已有 M20 索引、R001/R002 已说明任职有效期与真实证据未实现，本报告增量在于具体代码反例、信任域/签发边界、差异化撤权策略及并发验证。

## 1. 源码事实、反例与风险

| 边界 | 当前证据（固定 M20） | 缺口或反例（推断，非已复现漏洞） |
|---|---|---|
| 身份/职责 | [ProjectDeliveryService L87–107](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/project/ProjectDeliveryService.java#L87-L107) scoped 通过项目、tenant、Principal membership 查询，owner、manager 分别检查；[schema L516–552](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/resources/schema.sql#L516-L552) 限制同项目角色/Principal 唯一。 | [FixtureIdentity](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/identity/FixtureIdentity.java) 固定进程内认证映射、同一 fixture tenant；[FixturePolicy](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/policy/FixturePolicy.java) admission 只检查 AGENT 类型和特定拒绝主体。不存在动态 IAM、Assignment 生效/失效/撤回、独立信任域。两枚不同身份凭证由同一实际操作者控制时可以扮演双方；不同 Principal 不是安全域。SQL tenant 条件确有，真实第二租户、凭证独立与权限转派尚未实测。 |
| 测试独立性 | [L175–216](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/project/ProjectDeliveryService.java#L175-L216) QA 只能选择 VERIFY_CANDIDATE，系统根据已发布开发候选 mode 实际执行三项合成检查并生成 outcome 与 candidateDigest；开发者不能直接提交 PASS。 | QA 的实际行为运行在 ProjectDeliveryService 的 accept 阶段，随后创建 Control Task；不是由一个独立 QA Worker 在候选真实代码上运行测试。开发者、CP 维护者若能影响该测试逻辑、输入或签发渠道，可使错误候选被认可。固定历史版本字符串也不证明真实 Registry 的历史可读性。当前摘要绑定 JSON fixture，不是 Git tree、编译产物或测试套件的字节。 |
| 执行/发布 | [L219–265](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/project/ProjectDeliveryService.java#L219-L265) 锁项目后 accept 创建角色自有 Task，输入绑定 digest；publish 校验当前 role、完成 Task、引用、artifact 内容和版本、原 draft hash。 | M1 receipt 只确认摘要引用的执行，不证明实际测试过程；不能用它替代 QA provenance。未来若直接 UPDATE Assignment 行，work 查询 JOIN 当前 role 的 Principal 而非当时接受者；历史作者会被误投影、新任可能看见旧 draft，而其 Task 仍归原主。不能把“转派”实现为简单换 principal_id。 |
| 重规划和关闭 | [L267–307](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/project/ProjectDeliveryService.java#L267-L307) 发布 FAIL 追加新版本（最多三），PASS 使 READY_FOR_REVIEW；close 在项目行锁和事务中检查 manager、状态、当前 graphRevision、test-rN 的已发布 PASS 与摘要；存在 closure 时仅同操作键/版本/摘要重放。 [schema L577–597](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/resources/schema.sql#L577-L597) PK 限制单项目一个关闭收据、事件序列唯一。 | 对当前固定模型，并发关闭应由锁串行，但现有测试并未同时发起两个 close。当前 FAIL→PASS 的旧证据是 FAIL；READY 状态下没有候选/验收标准更新后使旧 PASS 无效的机制。未来真实 PR 或测试标准变化但 graphRevision 不变时，单靠旧 PASS digest 不足。经理换任/撤销或证据签发者被判定失信时也缺少提交点授权复核。 |
| 失败恢复 | publish/advance、close/事件同 DB 事务；[ProjectDeliveryIntegrationTest L113–187](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/test/java/io/agentpoc/ProjectDeliveryIntegrationTest.java#L113-L187) 有并发 accept、权限与私有 draft、旧摘要/版本拒绝、CP 重启后完成整改、精确重放和单 closure 行断言。 | 没有实际发布生产变更，更没有外部部署与本地关闭跨系统原子性。不能从单事务得出外部 exactly-once。重启场景是已持久化的旧 graph 恢复；并非中途强杀、IAM 失联、失效/迟到的真实 QA 报告。 |

源码中 `ProjectPlanner` 的目标是取得 QA evidence（不是假定 PASS），保持这一点：[L24–65](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/project/ProjectPlanner.java#L24-L65)。项目领域、Control Task、Worker 和外部部署不能被同一个 Task COMPLETED 或 GOAP effect 混为一谈。

## 2. 可核实业界对照（不是选型决定）

**开源 in-toto v3.0.0**（[release](https://github.com/in-toto/in-toto/releases/tag/v3.0.0)，发布页 commit 659942b）：[layout.py 的 Step](https://github.com/in-toto/in-toto/blob/v3.0.0/in_toto/models/layout.py) 用授权 key、threshold、输入/输出规则定义步骤；[verifylib.py](https://github.com/in-toto/in-toto/blob/v3.0.0/in_toto/verifylib.py) 的 verify_link_signature_thresholds 实际验证签名与授权，不同子钥同主钥仅计一次，低于 threshold 拒绝；verify_command_alignment 对命令不一致仅记录警告。对照[官方规范](https://github.com/in-toto/specification/blob/master/in-toto-spec.md) 的材料/产品匹配：验证链条应由可配置规则连接实际输入产物。**反例**：相同控制人持多把独立钥仍可能制造形式独立；签名正确并不等于测试真的对真实字节执行、测试集合充分或退出码合格。官方[安全审计 GHSA-p86f-xmg6-9q4x](https://github.com/in-toto/specification/security/advisories/GHSA-p86f-xmg6-9q4x) 明确提出代码运行与证据签发应隔离；[官方 v2.0.0 release](https://github.com/in-toto/in-toto/releases/tag/v2.0.0) 记载相关改进，不能把旧审计直接宣称为 v3.0.0 尚未修复的漏洞。借鉴授权签发与输入/输出证据连接，而非采用其全部协议或用签名替代 QA。

**成熟产品 GitHub Enterprise Server 3.20**：[Protected branches](https://docs.github.com/en/enterprise-server@3.20/repositories/configuring-branches-and-merges-in-your-repository/managing-protected-branches/about-protected-branches) 支持在新 diff/merge base 改变时使已批准 review 失效，也可要求最后一次有效推送的其他人批准；后者不一定清除所有旧批准。Required status check 可指定可信 GitHub App 来源，普通成功状态不能自动充当独立证据。[Deployments and environments](https://docs.github.com/en/enterprise-server@3.20/actions/reference/workflows-and-actions/deployments-and-environments) 支持审批者、禁止发起者自批、禁止管理员绕过的配置；默认管理员可绕过，可配置最多六名/组但只需其中一名认可，故不等于多人 quorum，且自托管 runner 并无由 environment 自动保证的容器隔离。其启示是将 code review、test check、environment approval 及实际外部变更区分，明确最新版本、可信来源和绕过策略。不能据产品功能推定当前仓库或任何部署已开启这些规则；本报告没有配置保护分支或部署。

辅助标准 [SLSA v1.1 provenance](https://slsa.dev/spec/v1.1/provenance) 将产物 subject、buildDefinition、builder identity 分开；[v1.1 requirements](https://slsa.dev/spec/v1.1/requirements) 要求高等级的签名材料隔离于用户构建步骤。采用其可验证证据字段思想，不声称项目达到 SLSA 等级或产品认证。

## 3. 最小设计修订（不新增控制面与规划器的耦合）

1. **ProjectAssignment 与身份授权**：角色不是 Principal、Principal 不是实际责任人。保留稳定 assignmentId 和不可变历史，新增有效期、状态、assignmentVersion、tenant、主体/代表关系、权限版本；受信 IAM/PDP 维护 actor/credential→有效委托/责任主体及控制域关系。开发生产者与验收者/负责人按项目策略检查实际控制主体及授权链冲突，不能仅比较 agentId；对同一人控制两个 Agent 或可代理两角色的授权拒绝 P0 独立验收。紧急例外需另行高权限、有效期、理由、审计，不默默放行。
2. **证据与工作项**：accept 固定当时 assignmentId/version、actor、task/attempt、输入 digest，历史作者只读；转派生成版本并显式撤销旧授权、选择安全复领/重建 task，不能将原 Task owner 私有资源指向新主体。已发布事实保留历史作者；当前可见性独立求值。QA 使用只读不可变的候选实际产物与独立验收标准/测试套件，测试执行器与开发者写权限、QA 签发密钥及可信验证器隔离；QA 不持部署凭证。至少绑定 tenantId/projectId、graphRevision、candidateNodeId + commit/tree/内容 digest、验收标准及 suite digest/version、qaAssignmentId/version、执行者与受信 runner identity、Task/Attempt、实际输入与报告/退出状态、签发者和时间。候选被替换、标准/测试套件改变、信任策略改变应改变验收 basis，不得仅改 graphRevision 外的字段后继续关闭。摘要无原文/受信签发/依赖可验证时不认定 PASS。先以 CP 可验证的受限本地 runner receipt 实证，后续才加 in-toto/DSSE 等通用 attestation；大文件保留内容地址和证据引用。
3. **Close 的执行点护栏**：经理负责决定而不是生成 QA 证据。将 graphRevision、latest QA report digest、实际候选/验收 basis、经理有效 Assignment、policy/authorizationEpoch 等共同作为显式 closure basis；在项目锁内用权威的有效权限与版本重新判定，而非事前查询后盲写。M3 [GovernanceService](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/governance/GovernanceService.java#L47-L77) 已有 epoch row lock、委托有效性/撤销思路，[L234–280](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/governance/GovernanceService.java#L234-L280) 有实际执行复核，但其作用域为合成目标动作，并未自动保护 M20 close；可复用合同概念而不混用 business action receipt。若内部 DB 承载权威授权，权限 epoch 与 project 锁统一顺序避免死锁；外部 IAM 只给出异步投影时不能宣称线性实时撤权，需短时有效授权、撤销同步/屏障及失效闭合；提交点无法确认高风险授权则拒绝。区分正常任期结束（当时合法签发的历史证据仍保留，是否满足当前验收由显式策略决定）、凭证泄漏/证据撤销（相关验收失效并重新验证）。已关闭事实不物理删改，后续记纠正/撤销事实；replay 只读原收据，仍需当前读取授权，绝不冒充新经理重新关闭。计划层不参与授权判断。
4. **版本兼容和状态恢复**：当前 API 三字段 Close 保持 fixture 语义；采用明确新契约或新的受控能力版本表达 evidence basis，不接受缺字段的旧客户端执行真实外部 release；老记录标记 legacy/fixture，不追填虚假签名或替换历史作者。以规范化序列化/字节哈希和 schemaVersion 约束跨 Java/Node 验证。验证器不可用、日志缺失、过期或未知信任状态时项目为等待证据/需复核，不产生虚假 PASS，也不将体系故障归咎为功能测试 FAIL。独立的实际部署/外部写入授权、幂等 ledger 与观测恢复不能由 closure receipt 替代。

### 替代方案、运维和成本

| 方案 | 结论/权衡 |
|---|---|
| A 保持五个 fixture、项目内同步验证 | 采纳作为教学/回归基线，开发成本低，但仅测试角色切换、合成行为和本地事务；拒绝用作企业真实审批。 |
| B 小步引入独立 runner、真实产物哈希和版本化 Assignment/Policy | **推荐**。只增加证据/身份端口和 Close gate，延续当前 Control Task 与项目聚合；无需新 Planner、独立微服务或付费模型。增加隔离 runner/测试运行、凭证轮换、证据持久化、故障恢复及拒绝原因维护；保留证据元数据/原始结果引用，按合规留存，不无限保留工作目录。 |
| C 全量 in-toto/供应链签名 + 外部代码托管保护/部署 gates 或企业 IAM | 真实多租户、多团队协作时更有价值，依赖 key/trust/runner/规则生命周期、跨系统集成与等待时间。作为后续适配，不把 GitHub 或某 CI 厂商变成 Project/Task 事实源。 |

未测算具体成本。先记录每次合格关闭的 runner 分钟/人工等待、证据存储、授权拒绝/恢复时延、误复测与重复执行数；先比较 A/B 同一合成 PR，不以 LLM token、单次测试快慢或五角色数量推导 ROI。P0 correctness 优先于吞吐；项目行锁内只做必要证据/权限核验，耗时测试在事务外执行，签发结果在事务内验证。

## 4. 最小可复现实验（交 Codex 独立验证；本次未运行）

固定 M20 SHA，在已有 HTTP/PostgreSQL 集成测试与 `scripts/verify-poc.sh pg18` 基础上使用合成数据；无真实业务、无付费模型。扩展测试可先在两个独立 fixture 作用域及本地隔离 runner 完成。

| 编号 | 实验安排 | 硬断言 |
|---|---|---|
| E1 身份/撤回 | 同实际控制主体以 DEV/QA 两个 Agent 提交；另测真实不同主体；QA accept 后撤任，保留旧 Task/凭证，尝试 publish，再显式授权新任；经理提交 close 与撤权竞争。 | 同控制主体不满足独立验收；旧授权拒绝新 publish；历史作者/Task owner 不改、不得泄露 draft/Trace；新任有明确复领路径；权限提交顺序决定成功或拒绝，不靠缓存碰运气。第二 tenant 同名角色/伪造项目引用拒绝。 |
| E2 真实证据 | 开发者提交候选 A 的固定内容（故意 FAIL），仅替换报告声称 PASS 或使用 A 之前成功的报告；独立 QA 以只读不可变 A 验证，再以修正 B 实测；尝试替换 suite、runner、候选字节或让 DEV 写 QA 证据。 | 只接受可信签发来源、确切当前 candidate+suite+Assignment 的真实运行记录；A FAIL，B PASS；签名正确但输入与报告不对应、未知结果、非独立签发均不能关闭。测试实际读取 bytes 而非仅字符串引用。 |
| E3 旧 PASS | 先获得 A 的已发布 PASS，随后在未关闭时变更 candidate 或验收 suite/policy，保留原 graphRevision 作负例；再获取 B 的新证据。 | 即使原 digest/revision 恰好匹配旧请求也拒绝关闭；显式产生新验收 basis，旧证据历史仍可读；新有效 evidence 才能关闭。这是当前 FAIL→PASS 测试未覆盖的失效语义。 |
| E4 关闭并发/崩溃 | 对 READY 项目用两个连接同时发 exact same close；另一个项目发不同 operationKey/版本/digest；模拟数据库事务回滚或响应丢失后重启。 | 同键同 basis 只有一个项目 closure + 一个 PROJECT_CLOSED 事件，重放原收据；不同键/版本/摘要冲突，不会多建事实；失败回滚无半条事实；响应未知可读原收据，不触发外部执行。每组检查 DB 中实际的 closure 行和事件。 |
| E5 外部效果边界 | 关闭已成功但模拟部署 target 拒绝/临时不可达；测试授权过期和 stale target receipt。 | 项目关闭与实际发布状态独立，不能因关闭跳过 M3 风格外部动作批准/目标版本复核；不宣称部署完成或重复执行。 |

**验收门槛**：E1/E2/E3/E4 是 P0 实验，至少在可重启真实数据库、实际独立验证路径上过关才允许宣称真实验收权限边界；E5 在引入真实发布前通过。测试日志/输入版本、签发和真实执行结果由 Codex 复核，后续由用户选择采纳，不因本报告自动更改设计。评审本身不产生新问题、开发任务、合并或批准。
