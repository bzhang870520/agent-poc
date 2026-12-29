---
id: C004-review
source: dot
kind: review
review_of: C004
decision_blob: d9e0970b9cbe0c03b992af6258a9b6772fe86b86
baseline: fd0de19ab37cffa5be697be19ecceed2730aa895
review_date: 2026-12-29
recommendation: modify
---
# C004 · P0 独立评审：M21 任职版本、角色转派与权限撤销

**结论：采纳分阶段实施方向；具体接口与失效策略建议修改后采用。** 最重要的不是增加 transfer 接口，而是建立一个不可绕过的 ProjectWorkAttempt → ControlTask 权限绑定。否则转派入口安全、项目页面安全，旧 Task owner、Inbox、Worker 或 Workspace 仍可绕开撤权。M21 可以只验证同库、受控 fixture 身份和无真实外部副作用的执行，不提前接企业 IAM，也不把合成 QA 判定升级为真实发布许可。

决策：[C004](https://github.com/bzhang870520/agent-poc/blob/main/01-Outbox/C004.md)，blob `d9e0970b9cbe0c03b992af6258a9b6772fe86b86`；开发基线 [M20 fd0de19](https://github.com/bzhang870520/agent-poc/tree/fd0de19ab37cffa5be697be19ecceed2730aa895)，前次独立评审 [C002 2923b4a](https://github.com/bzhang870520/agent-poc/blob/2923b4a9376bcd0f30e2f729861a22ad8728ccef/00-Inbox/C002-review.md)。核对远端里程碑分支列表至 M20，[PR #21](https://github.com/bzhang870520/agent-poc/pull/21) 仍 open/draft、未合并、head 与基线一致；C004 自述采用的是 B 的渐进方向，不是已批准或完成的 M21 细节。C004 报告的 PG18.7 直接换任、并发关闭、事件失败回滚及候选篡改实验，本次未复跑、未取得独立原始运行记录。以下代码事实为固定 SHA 只读核验；反例为源码推断，实验是验收建议，不冒称已通过。与 C002 不重复讨论通用 QA 签名方案。

## 一、三处反证：职责、权限闭包与恢复

### 1. 拒绝同一 Principal 兼任，不足以拒绝历史自批与管理员代理

**事实：** [ProjectDeliveryService L78–107](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/project/ProjectDeliveryService.java#L78-L107) 当前 work 通过角色联表获取现任，owner 判定依据该 Principal；[schema L527–552](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/resources/schema.sql#L527-L552) 每角色仅一行、每项目每 Principal 唯一，无历史任职及工作领取。现有 [FixtureIdentity](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/identity/FixtureIdentity.java) 只是进程内静态身份映射；不能从不同 token 推导实际控制主体或授权独立。

**反例 A（时间维度）：** 开发者 D 在曾任 DEV 时发布候选 X；撤任后成为 QA 或借另一个 Agent 代表 D，现任 DEV 变为 E。仅校验当前槽位的责任主体与控制域，X 会被 D 自己验收。反过来，QA 先对 X 生成证据后换任至经理，可能出现“验收与关闭不是独立主体”的策略冲突。另有 A 管理员调任 B、B 再给 A 赋业务角色，或管理员使用他控制的代理 Principal 任职；仅禁止“给当前登录名 self-assign”仍不足。

**建议（项目 Policy，而非模型规则）：**
- 对 DEV/QA/Manager 分别明确策略关系矩阵，包括是否要求 QA 和关闭经理独立。C004 已提出三者分离，按**实际 actor/subject、represented principal、可信 controlDomain 与 delegation authority chain**核验，不信任请求头自报信息。受信 fixture 映射由独立 provisioner 配置，不暴露任职管理员修改身份根、控制域或授权策略的接口；任职管理权不自动取得读取、执行、审批、委托、impersonate 权力。
- 管理员仅获特定 tenant/project/role 的授予权，目标主体资格与允许授予范围进行交集检查，目标不允许与管理员及其受控主体等价。禁止管理员同时持项目业务权能；若允许管理员在未来转成业务角色，应另有职责清洗和历史控制冲突校验，不靠清除槽位“洗白”；PoC 直接禁止该项目历史任职管理员成为业务执行或关闭主体是更小且可测的保守策略。独立的高权限治理者仍是信任根，不能声称防住其串谋。
- 每个候选和 QA evidence 保存不可变 producer assignment/version、actual actor、represented subject、控制域证据来源/版本、被验证的候选/验收 basis。发布/关闭检查**历史对应产物的生产者、签发者及当前关闭主体**，而不是所有历史任职者一律禁止，也不是只看现任三个槽位。业务身份换任正常结束不自动推翻当时合法且仍受信的已发布证据；控制域后来被判与开发者同源、签发信任撤销或来源无法证明时，关闭阻断等待重新验证。先固定这一版本化判断，真实供应链签名留待下一阶段。
- 数据层将 stable slot、不可变 appointment version、end event、当前指针分开。区分 slotVersion（指针/空缺状态也递增）与 assignmentVersion、authorizationEpoch；每个领取额外有 generation；Worker execution attempt/lease epoch 独立。FK/UNIQUE 约束必须绑定同 tenant/project/role + 具体 assignment version，不能允许跨项目借用相同 assignmentId 或绑定其他项目的 Task。现任唯一性应按槽位/当前指针约束，并显式检查实际主体的当前角色冲突；到期不能依赖定时清理而直接视作有权。历史领取只引用固定接受人，不 JOIN 现任来决定历史作者。

### 2. 保留 Task owner 并撤销项目访问，必须关闭所有授权旁路

**关键发现：C004 已列 Project/Task/Trace/Artifact，仍需显式纳入 Inbox/ACK、终止命令与托管 Worker/Workspace 入口。** 基线现行代码均没有动态项目任职一层。

| 基线路径（源码事实） | M21 必须建立的护栏 |
|---|---|
| [TaskService L74–125](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/task/TaskService.java#L74-L125)：admitFromProject 是保留前缀调用；get 只判 tenant 和 caller_principal_id。 | 在 Task admission 同一 DB tx 写入独立且不可变的 project-work-attempt 绑定；不能只从 submission key 解析关系。读取需原 Task authority **且** 当前项目/领取作用域；无绑定的普通 Task 维持原行为；被标记为项目来源却丢失绑定则 fail closed，不能降级普通 Task。 |
| [TaskTraceService L54–104](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/audit/TaskTraceService.java#L54-L104)：先检查 owner，再 REPEATABLE_READ 查询授权范围内 facts。 | 统一 ProjectTaskAccessPolicy，在同一权威快照过滤 Trace 事实；不能先在另一个事务判断再读敏感数据。新任不可读旧任务草稿/Trace；原任的历史 Task owner 保留为事实，不是永久读取权。系统审计权限与业务读取分离。 |
| [TaskService L263–285](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/task/TaskService.java#L263-L285)：Artifact 查询、Inbox 列表和 acknowledge 都只 JOIN cp_task owner。 | Inbox 本身暴露 taskId/artifactId，即使 UI 隐藏项目也可从原 Inbox 得知迟到结果，再凭 artifactId 读取；ack 亦为写操作。过滤 list 而非仅 GET，旧 delivery 的 ACK 和 replay 也需当前权。对于已经失效的领取，迟到结果仅留受限内部执行账本，不给任意新/旧角色普通 Inbox 继续推送。此前已发出的消息、下载或缓存无法被数据库撤权追回，明确这一限制。 |
| [ControlPlaneController L40–59](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/http/ControlPlaneController.java#L40-L59) 与 [TaskLifecycleService L38–84](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/task/TaskLifecycleService.java#L38-L84)：Task owner 可读 termination、请求 cancel/dispose，资源锁按 dispatch → attempt → task。 | 冻结离任者的历史项目 Task 命令权，包括 cancel/dispose 与 receipt replay。转派不是外部 side effect 完成或 Task 强制成功；内部 coordinator 必须有独立最小权限与操作原因，按既有 Task lifecycle 规则清理或隔离旧 attempt，而非 impersonate 原 role。 |
| [TaskService L137–159、203–258](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/task/TaskService.java#L137-L159)、[WorkerGateway L181–219](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/worker/WorkerGateway.java#L181-L219)：claim 锁住 dispatch，managed Worker 为 Task owner/seed 建立 Workspace；completion 锁 attempt 再 task，校验租户、lease、注册与 Workspace delegation，然后可产生 Artifact/Inbox，当前无 ProjectWorkAttempt generation。 | 禁止失效未执行的旧领取再获得新业务执行许可；已执行的旧 Worker 允许在受控账本精确记录历史结果（不将其发布到项目、不授予新角色访问、不通知已撤权者）。旧 workspace seed/ownership 不等于新领取的资源权；A→B→A 即使 actor 与摘要相同也不得复用旧私有 workspace 或 checkpoint，需代次化 seed/绑定或单独隔离；只读候选共享须另有受信引用。 |
| [WorkspaceGatewayController](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/http/WorkspaceGatewayController.java) 与 [WorkerGateway L345–526](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/worker/WorkerGateway.java#L345-L526)：另有 checkpoint、owner/delegated/worker snapshot、grant/delegate、stage/promote、complete。 | 在 M21 明确哪些对项目 M1 Task 可达、逐项测试；不可达的入口应明确拒绝而非猜测无风险。当前 M1 是受限 read-only fixture，不能把未来真实 Coding Worker 的权限回收说成已完成。撤权后也禁止从旧 workspace 派生新 delegation/Task，或复制私有 checkpoint 来恢复。当前 A2A 网关按 caller/协议映射，M21 不新增项目 A2A 路由；未来若接入，同一权限闭包必须覆盖 GetTask、stream 每次披露、Inbox 和重连。 |

**设计选择：** 不在所有业务服务复制项目规则，也不把 TaskService 反向依赖整个 ProjectDeliveryService。建立轻量权威 binding / authorization port，以 immutable origin 标志和 tenant/project/work attempt 键定位，对外用户操作统一 PEP；内部 publisher/Worker 的签收与业务授权独立。默认禁止未列出的动态项目派生路径。授权与返回的数据同一 DB snapshot 读取，定义“撤权提交以后开始的新读请求必须拒绝”；较长 in-flight Trace 若已取得旧 snapshot，仍可能因 MVCC 返回旧结果，不能宣称物理即时擦除。若需要更强边界，可在生成响应前重查 epoch、终止订阅，或读事务持共享授权锁至生成响应；网络上已发出的字节无法追回。高风险写必须使用下面的串行化规则。

### 3. 创建者、当前经理和请求身份不可混用

**事实：** [ProjectDeliveryService L136–158](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/project/ProjectDeliveryService.java#L136-L158) 当前 create 以 tenant + manager_id + submission_key 幂等，冲突时返回 scoped project view；manager 校验使用固定 manager 主体。直接更新 manager_id 破坏唯一键原状态。C004 保留创建者与现任分离是正确的，但需要补齐语义。

**反例 B：** A 创建 P 使用 key=k，响应丢失；转派 A→B；A 重放、B 使用同 k 重试。若将 idempotency 绑定现任经理，A 的记录会消失或 B 会创建第二个 P；若缓存整个原视图直接返回，A 即使撤权也能读出私有内容；若旧 key 与新 key 只按业务参数比较，两个意图相同但独立的新项目又可能被误合并。

**建议：**
- 保留不可变 createdByPrincipal / representedSubject / 创建意图 hash、原提交 key；新 create 的授予主体由独立 provisioning policy 决定，不靠“当前 manager”来创建尚不存在的 project。原唯一键可保留为 legacy；动态 create 建议显式租户范围的 ProvisioningIntentId（若业务要求跨操作者同一项目去重）和当前读/创建授权，另提供 tenant-scoped command key。若保留原 caller-scoped key，B 同 k 只能是不同 caller 的新命令，绝非自动接续 A 创建；需从已有 projectId 或受权 intent 读取/恢复，而非在转派流程调用 create。不要无条件将所有 k 改为全局唯一。
- 对 revoke/assign/transfer/accept/publish/close 明确命令 namespace、授权 scope、稳定 caller identity（包括 represented subject，不能用可变角色名）、operationKey 和 canonical request hash（含 target/预期 slot version/领取 generation/reason 的约定字段）。事务内先确认当前执行/结果读取权，然后查已有 command ledger；精确命中返回原 effect receipt 的**当前授权投影**，不再比较现任应有的下一版本（否则响应丢失后精确重放会被错误当成 stale）；未命中才做 expectedVersion CAS、新授权与写入检查。同键异内容 409；权限丢失返回符合隐藏策略的 403/404，而不是返回原私人响应。历史收据不必等同于完整当前 ProjectView；分别提供有权限的查询。关闭之后只读原事实，不重新关闭。拒绝历史 replay 不删除 ledger、不释放 key。对 late request 明确保留期 (至少覆盖项目寿命/重试窗口)，不能因 TTL 过短重新执行旧意图。
- 旧工作领取 Task key 加稳定 generation；M1 key 的 regex 限制 128 字符（[TaskService L29–30、65–78](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/task/TaskService.java#L65-L78)），若新版组合 UUID/slot/version 较长，使用版本化规范串的确定性 hash + 保留前缀，具体成分另存而不丢失审计。A→B→A 必有不同 generation/taskId；网络同请求 retry 必须同 generation/taskId。业务领取 generation、Task ID、Worker retry/lease、Session 不是同一个编号。

## 二、原子 transfer、先撤后领和锁顺序

**结论：同库 fixture 下建议默认原子 transfer；独立 revoke→assign 作为有意空缺或紧急撤权的路径，不是正常转派的隐式重试。** 
- Transfer 的一次提交应同时结束 old assignment、推进 slotVersion、建立新 appointment、使未发布 work attempt 失效、保存 command receipt/audit，避免两位现任或无审计的空窗。目标不符合资格、控制域冲突、旧 version 不符、任何审计/DB写入失败则全部回滚，旧状态仍完整。若是安全撤权而候选继任尚不合格，应该明确 revoke 先落地，slot 为空且停收任务；assign 独立命令、独立预期版本，不能因为新任失败恢复旧权。分阶段流程可在后续授权后恢复，不自动重放失败 transfer。对于已经发布证据，仍须验证当前信任状态，正常换任不篡改作者。
- **锁反转反例**：基线 project 写先锁项目，M3 [GovernanceService L47–77、108–115](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/governance/GovernanceService.java#L47-L77) 先取 permission_epoch，撤销会递增；Worker 完成已持 attempt→task。如果在 completion 持这些锁后调用需 tenant epoch/project lock 的通用角色校验，另一转派线程已持 epoch→project 并等待 task/attempt，会形成反转。仅在项目方法内规定顺序并不够。全链路先读无锁 origin 指针，拿锁后复核绑定及当前版本，确保每个动态项目保护写遵循**统一可证明的总序**；不得在持 Task/Worker 锁后首次进入授权/项目锁。对当前已持 Worker slot/dispatch/attempt/task 锁的调用图列完整锁图；若重构代价过高，推荐在 transfer 事务只提交新版项目权限和 work-generation fence，不同步等待/终止旧 Worker；Worker 侧仅记录受限历史结果，物理清理另按现有 dispatch/attempt/task 方向完成；任何新发布或读取一律依据 generation/epoch、不能因为旧任务仍运行而放宽权限。需要受保护外部执行的未来 Worker 必须另有前置权威 fence，此轮不允许真实外部副作用。
- 在同库权威模式按 tenant auth row → project row → slot/work row（确定性键序）控制新业务写，对兼容路径分别证明共享同一顺序，严禁回调锁倒置。Tenant epoch 是乐观快照是否仍有效的标识，变更需重算，而非无条件让所有历史证据失效。明确 PostgreSQL 隔离级别；在持锁后权威重读，不依赖获取锁前的缓存或 REPEATABLE_READ 旧权限快照。时间条件用数据库实际时钟，定义关键写的 authorization check/linearization point；若过期发生于事务中间，约束事务长度并在最终写前复核，不能宣传绝对在过期纳秒之后无任何已开始操作。
- 生产外部 IAM 无同库事务时，此证明失效。权限撤销信号、短有效授权、远端写前 PEP、失联拒绝和相应审计需要单独设计；M21 不接它是正确范围。

## 三、外部一手实现对照

1. **开源 Kubernetes v1.35.0 RBAC**：[官方 1.35 RBAC 文档](https://v1-35.docs.kubernetes.io/docs/reference/access-authn-authz/rbac/) 区分 Role 与 RoleBinding，roleRef 不可修改，并限制创建/更新 binding 的授予范围；[v1.35.0 实际 RoleBinding storage 源码](https://github.com/kubernetes/kubernetes/blob/v1.35.0/pkg/registry/rbac/rolebinding/policybased/storage.go) 的 Create/Update 路径除了显式授权 bind，亦检查调用者是否已有被授予权限，未通过拒绝；存在特权绕过等明确条件。启示：仅有任职管理 API 的 UPDATE 不等于可赋予任意能力，授权对象必须稳定；项目任职管理员应具独立且有限 bind 权，而非获得所管理角色的一切动作。[1.35 RBAC best practices](https://v1-35.docs.kubernetes.io/docs/concepts/security/rbac-good-practices/) 提醒部分资源访问能间接提升权限，因此禁止通过凭证、impersonation、策略管理侧道获得业务角色。反例：Kubernetes RBAC 并不为两个先后担任角色的人执行项目历史职责分离，不能照搬 RoleBinding 代替 evidence lineage；K8s namespace 也不是本 PoC 的 tenant 安全证明。
2. **成熟产品 Camunda 8.9/Tasklist V2**：[User task lifecycle](https://docs.camunda.io/docs/8.9/apis-tools/frontend-development/task-applications/user-task-lifecycle/) 把 assignment 与工作状态解耦、允许转派及清除 assignee，要求应用负责授权；[Assign API](https://docs.camunda.io/docs/8.9/apis-tools/orchestration-cluster-api-rest/specifications/assign-user-task/) 说明分配可遇阻塞 listener 和 504，说明超时不可靠地表示操作未发生；[User task authorization](https://docs.camunda.io/docs/8.9/components/tasklist/user-task-authorization/) 区分 READ/CLAIM/UPDATE/COMPLETE，process-level permission 满足时不会再要求 task property 权限。启示：管理权限与工作权限分离，并把外围读取/更新路径纳入同一套裁决。反例：若在 M21 给项目经理或管理员 broad task-owner/read fallback，再叠加细粒度项目权限，广域放行可能绕过撤销；须对 project-origin task 明确限制而非 OR 合并。Camunda 同一 UserTask 转派不代表应改写本项目跨 Harness ControlTask 的历史 owner 或 checkpoint。
3. **可靠性参照**：AWS Builders' Library [Making retries safe with idempotent APIs](https://aws.amazon.com/builders-library/making-retries-safe-with-idempotent-APIs/)（厂商实践说明，2026-12-29 查阅；非新产品 API 承诺）强调 caller 相关 request identity、与写入的原子记录及不同意图/迟到请求的处理；借鉴其明确重放语义，但本项目对已撤权调用者不披露旧响应。PostgreSQL 18 [explicit locking §13.3](https://www.postgresql.org/docs/18/explicit-locking.html)、[transaction isolation §13.2](https://www.postgresql.org/docs/18/transaction-iso.html) 说明一致的锁获取顺序、MVCC 快照、冲突与事务重试边界。它们不能自动提供应用权限一致性，必须由实际事务与测试证明。

## 四、替代方案与落地代价

| 选项 | 判断 |
|---|---|
| 直接改 assignment 与 cp_task.owner | 否决。破坏历史证据、所有权/Inbox 路由和创建幂等，产生数据披露或双重授权。 |
| 稳定 slot + appointment version + generation/binding + 受限权限端口 | 推荐（修改后）。M21 只做受控新项目、QA 转派/经理撤权、无真实外部执行，直到权限闭包与反例全部通过再开放其他角色。可复用 TaskService、Worker、Trace、既有 lease/epoch 无需新 Harness；需额外 DB 行/索引、迁移、统一 PEP 对 API 及 Worker 路径的联调。 |
| 立即引入独立外部 IAM/关系授权系统/分布式事务协调 | 现在不采纳。长期可将权威 PIP/PDP 换成外部适配，但同库安全证明不能直接外推；增加网络、策略传播延迟、密钥管理、可用性与 fail-closed 运维负担。 |

迁移策略：用独立版本与受控启动开关，先验证 M20 clone 重复迁移与 schema 版本；legacy 可查询历史，不能伪造缺失身份映射/委托，将未能证明的旧项目继续保守静态权限或仅专门授权读取，不暴露动态写。只新建 dynamic 项目；任何旧客户端访问动态项目写入和派生接口必须被明确拒绝。旧 binary 同数据库运行可能忽略新增列/权限，因此禁用动态写入口不等同于允许旧 binary 回退；启动/部署进行 schema capability gate，故障通过前向修复或隔离库恢复而非混跑。记录迁移前后基线数量/hash、创建键、事件序列及旧收据；备份恢复演练，不声称零停机。

未测吞吐或费用。租户单行 epoch 锁会使无关项目高频 accept/publish 互相争用，先用正确但保守的同库锁验证正确性，采集跨同 tenant 两个项目的锁等待 p95/p99、deadlock/lock timeout、正确拒绝率、领取重试数、无主领取清理时延、存储增量及每次重领额外 CPU/Worker 时间；若实测争用显著，再考虑项目 scope 的授权版本和租户访问变化的有序失效屏障，不能直接拆锁牺牲先后语义。高延迟不是放行理由。

## 五、独立最小实验（未执行，建议由 Codex 在 PG18.7/现有 HTTP 集成路径实现）

| 验收 | 输入与故障注入 | 必须断言（查 DB 和实际 API，不只看聊天/项目状态） |
|---|---|---|
| E1 职责轮换 | D 以 DEV 发布 X，转去 QA 或控制域相同的另一个 Agent 申请 QA，E 接任 DEV；QA 证据签发人调为经理；管理员 A 经 B 代理试图给自己受控主体赋权；另一合法独立主体对同 X 验证 | 检查历史生产者/签发者、实际与 represented主体、可信控制域；违反策略拒绝，合法独立者通过。管理员无权读草稿、发布或关闭，不能改 identity root；两个租户同名主体互不匹配。 |
| E2 权限闭包 | QA A 已领取（分别在运行、COMPLETED 未发布）；转派 B。用 A/B 的凭证直接访问 Task、Trace、Artifact、Inbox list/ACK、termination/cancel/dispose、Workspace read/grant/delegate/派生 Task；旧 Worker 迟到 completion、claim/replay、checkpoint/文件路径；另外普通 Task | 原任和新任都不能读旧私有内容或发布旧领取；旧结果不产生可见 Inbox/项目事件推进；无授权派生；历史作者/Task owner 不变；不可达入口明确拒绝，普通 Task 不受影响。B 只从已发布输入新领，A→B→A 即使摘要相同也有新 Task/gen/私有资源；重启验证。已发布共享内容仅按现任成员/显式审计权可读。 |
| E3 创建/命令重放 | A 建 P，丢弃成功响应，转给 B。A/B 分别重用 k、异 payload、过期 expectedSlotVersion；在有授权与已撤权两种情况下重放；两管理员同 expectedSlotVersion 并发 transfer，丢失成功响应后 exact replay | P 唯一，原 createdBy/键不变，恢复同 P 不泄露旧 draft，不把另一 caller 意图误合并；有权 exact replay 不因版本已增长失败，无权拒绝、无重复写。同键异内容冲突，单任职变更/事件；已发布不重复、旧收据未被覆盖。 |
| E4 两种转派恢复和锁序 | 在 end old/new appointment、记录 work fence/command receipt、记录 audit 的各点使事务失败并重启；转派与 Worker complete / accept / publish / close 两顺序竞争，用 barrier 固定锁时序；单独 revoke 成功后 assign 失败；同租户另一个项目并行 | 原子 transfer 无半次事实，撤权先提交则旧角色业务写被拒，先合法写则保留原事实但不会追加越权效果；单独 revoke 后空缺而非恢复旧权；无永久死锁，不在锁内调用远端或模型；统计 lock timeout/deadlock 及完整事务重试，旧 Worker 账本不反向锁项目。 |
| E5 兼容与撤权读边界 | M20 克隆库迁移两次，原收据/Task/事件计数及校验一致；旧客户端访问 dynamic，分别在撤权前取得读快照及撤权提交后重新访问；模拟 authoritative permission 读取失败或有效期到达 | 旧动态写拒绝，不回落静态；历史数据真实，原幂等不重复；撤权后新请求全路径拒绝；长读的明确快照边界和短时检查符合合同；权限不确定/过期 fail closed。 |

**放行建议**：E1–E5 作为 M21 P0 的最小验收门槛，重点先通过 QA/经理两条路径，再决定是否扩展通用转派。真 QA 证据、真实外部效果、跨 IAM 强一致撤销、跨 Harness 私有会话迁移都不在本次证明范围。本评审只提供架构建议，不改接口/代码、不新增任务或问题，也不是对 C004 提案细节的自动批准。
