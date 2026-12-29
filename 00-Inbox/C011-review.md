---
id: C011-review
source: dot
kind: review
review_of: C011
decision_blob: 84d829b177b3e12aefe24ce2e78ad5e1100b6f02
baseline: fd0de19ab37cffa5be697be19ecceed2730aa895
review_date: 2026-12-30
recommendation: modify
---
# C011 · P0 独立评审：M25 个人会话授权、跨节点撤权与灾备

**建议：采纳个人工作台作为主验收入口；采纳同库权威提交方向；修改并验证同步确认、身份撤权和会话出口边界后，才扩大部署。** 这是从“项目里的五个固定 Agent”转向真实用户、独立 Agent 身份及可撤销业务委托的关键一步。也把 C010 的外部文件锁/第二连接检查问题收敛到一个数据库事务。此次不重复 C010 对证据轮换和 DeliveryCycle 的一般建议，而着重检查新入口与复制/灾备承诺。

## 一、证据边界

- [C011 原文](https://github.com/bzhang870520/agent-poc/blob/main/01-Outbox/C011.md)，核对 blob `84d829b177b3e12aefe24ce2e78ad5e1100b6f02`；关联 [C010-review](https://github.com/bzhang870520/agent-poc/blob/7702860dceb4d48e826b449b3fce76b0e023570d/00-Inbox/C010-review.md)。
- [M20 fd0de19](https://github.com/bzhang870520/agent-poc/tree/fd0de19ab37cffa5be697be19ecceed2730aa895) 仍是可取得的公开工程基线，[PR #21](https://github.com/bzhang870520/agent-poc/pull/21) open/draft、未合并、head 不变。M24 `8a776880d50516f9a8a309a4e5ca4e37d4627d90`、M25 验收基线 `9f955c07f045067d70e8ee0cadd8661579d77663`、实现 `ddbea74c825ba1bddfbc9617993fb7582149056a` 均通过 GitHub exact SHA 查 commit，返回 No commit found。未获得 M25 代码、浏览器原始记录、数据库配置或独立运行日志。
- C011 自述两个浏览器各 10 个用户操作、64 次并发竞争（12 个撤权前提交、52 个拒绝）、两个换班样例、双节点切换和恢复、旧版 153 Java + 7 Node 等。作为有待独立复核的本地证据，不将其写成跨主机、真人盲测、企业生产 IAM 或独立安全评估结果。本评审为方案及外部源码对照，不声称执行下列实验。

## 二、个人会话不是身份，不是授权授予者

### 一手对照

1. [Keycloak 26.8.4](https://github.com/keycloak/keycloak/releases/tag/26.8.4)（发布 tag `25276df`），[AccessTokenIntrospectionProvider.java L197–249](https://github.com/keycloak/keycloak/blob/26.8.4/services/src/main/java/org/keycloak/protocol/oidc/AccessTokenIntrospectionProvider.java#L197-L249) 及 [L286–362](https://github.com/keycloak/keycloak/blob/26.8.4/services/src/main/java/org/keycloak/protocol/oidc/AccessTokenIntrospectionProvider.java#L286-L362)（核对 blob `37dcfa0f02bfeec05c0f2a0ee4f5ea44d3a794e3`）：检查 token、客户端、用户/session、有期限及撤销相关判断、转换 token 后核对 audience。其 audience 验证存在 server/client 配置例外，见[同版本升级文档](https://www.keycloak.org/docs/26.8.4/upgrading/)。因此应实测该版本和实际 realm/client 配置，不能仅因每次 introspection 就认定正确。
2. [OIDC Core 1.0 errata 2 §5.7、§8](https://openid.net/specs/openid-connect-core-1_0-errata2.html) 明确 issuer 与 subject 组合的身份语义及 pairwise subject；[RFC 9700（2025-01）](https://www.rfc-editor.org/rfc/rfc9700.html) OAuth 安全最佳实践，[RFC 7662 §2、§4](https://www.rfc-editor.org/rfc/rfc7662.html) 的 token introspection 是当次授权服务器信息，不是业务系统的原子授权写入；[RFC 8693 §1.1、§4.1](https://www.rfc-editor.org/rfc/rfc8693.html) 区分代理与冒充、表达 actor，不能据此推导交换 token 自动同步撤销。
3. 成熟产品对照：[Microsoft Agent 365 的 Agent Authority](https://learn.microsoft.com/en-gb/microsoft-agent-365/guidance/agent-authority)、[Entra Agent ID Conditional Access](https://learn.microsoft.com/en-us/entra/identity/conditional-access/agent-id)（在线文档 2026-12-30 核对，部分助理控制明示 preview）。人代理调用与 Agent 自身权限是不同访问模式；资源策略和审计需要区分人的上下文与实际 Agent actor。类比不等于 Keycloak 已提供相同企业治理功能。

### 具体边界及反例

建议把五类标识分开：外部登录主体 `(issuer, subject, identityIncarnation)`、企业 Principal/组织任职、浏览器认证会话（含 loginGeneration）、个人工作会话（持久化业务 Session）、Agent 身份及委托。按受信 issuer 配置和企业映射识别 tenant；不从邮箱、用户名、可自填 tenant、会话 ID 或当前浏览器标签识别权限。pairwise sub 不应在不同客户端凭邮箱自动合并。重新建域、恢复旧用户或映射变更不得沿用未验证的身份关联。认证 token 不等于业务 Task 授权；Agent 使用 client_credentials 只说明服务主体是谁，不能作为委托证明。若将来对接 OBO/token exchange，仍需控制面校验实际与代表主体及业务范围。

委托事实建议含确切 grantId（永不复用）、来源 human Principal/身份及任职版本、agent Principal/实例身份、tenant、sessionId、确认的输入快照与版本、capability/actions/resource scope、允许输出接收方、有效期、撤权/上游依赖、授权依据与 policy epoch。实际权限为当前身份/资源许可、Agent 许可与该委托三者的交集；模型或调用者不能扩展。会话可在浏览器登出后继续存在，**是否允许后台 Task 继续**由明确委托类型/期限决定；登出、切换用户、离职、撤销委托、停止运行和删除会话并非同一动作。撤权不删除历史或清理责任，但不允许旧 Task、Inbox、Artifact、子委托或 Workspace 重新取得数据访问。必要时独立定义脱离发起人后仍有组织业务权限的 Agent as self，不默默继承人的令牌。

反例 A：用户 A 的浏览器请求未结束，切换成 B 后 A 的 SSE/下载响应到达同一页面。服务器判定它曾合法也不能允许 B 看到 A 的内容。账号切换必须更新 loginGeneration、丢弃不匹配的异步响应，停止旧流，清理该账号的页面状态、下载预览、IndexedDB/Service Worker/HTTP 缓存等私有数据；不把服务器已发送字节视作可远程撤回。采用安全 HTTPS、精确 redirect URI、PKCE S256、一次性 state/nonce 与浏览器绑定、服务端安全 cookie 和 session rotation、CSRF 检查；敏感链接与日志不携带 token。ID token 不能当 API access token。用户确认必须具体到输入范围、接收者/动作，非自然语言泛授权。

反例 B：旧 access token 仍是 active 或刚 introspect 成功，但企业目录已经发出离职事件/身份撤权，业务数据库还未同步，或者新映射变更。应区分两类“撤权确认”：控制面已在权威库提交 grant/identityEpoch 撤销后的强保证；外部 IAM 已禁用但未被本地权威接收时的传播合同。两者不能用一个 200 表示。外部事件处理要可追踪、防重放、有单调版本和真实性检查，落库后返回受控撤权 receipt；高风险操作在线核验且权威不可达 fail closed。实时核验只消除部分陈旧授权，不消除外部检查和本地事务之间的时间窗；只有把有关权限变化纳入同一权威提交顺序，才能承诺该顺序内即时有效。离线 token/长权限或过宽的 audience 例外默认不开放，不能仅凭助手 token 合法推断其具体 grant 合法。

### 下载及输出受控

[AWS S3 presigned URL 产品文档](https://docs.aws.amazon.com/AmazonS3/latest/userguide/using-presigned-url.html)（在线文档 2026-12-30 核对）说明签名 URL 可由持有者在有效期内使用，其寿命也受签发凭据及资源政策约束。因此直接发存储 URL 不天然支持 CP 单条 grant 即时撤销。M25 若要求撤权后新下载一律拒绝，应由认证资源网关按最新 grant 和对象版本授权每个新 GET、Range、重连请求；不泄露可绕过的稳定原始对象路径。已经获准开始的流可在有限长度/时间内完成（提案承认旧响应晚到），更严格需求要按 chunk 再授权/可中止，但不能抹掉已交付内容；应声明实际读取授权线性化点及上限。由 CP 管理授权，Worker 按快照最小读取，业务发布检查 current grant，Cleanup 单独授权。任何旧 URL、artifact 缓存或重放收据不得绕过这层。

## 三、同步主备：从“本地提交”到“对外确认”不能混为一谈

**本次最重要的新反例。** [PostgreSQL 16 WAL 配置](https://www.postgresql.org/docs/16/runtime-config-wal.html) 中 remote_apply 在正确配置同步 standby 时等待 WAL 已应用；若同步 standby 列表为空就不提供远端等待，而且事务级设置可改写握手。更关键的是，[PostgreSQL REL_16_16 syncrep.c L285–330](https://github.com/postgres/postgres/blob/REL_16_16/src/backend/replication/syncrep.c#L285-L330)（核对 blob `2455841d6b4eaeccdfaff4f0df4e4fd9fb227f52`）在等待同步复制时遇到 backend 死亡/请求取消，源码有“已在本地提交但可能未复制”的警告分支。[Patroni 3.3.11 replication modes](https://patroni.readthedocs.io/en/rel_3_3/replication_modes.html) 同样指出，即使 strict 模式，取消复制等待仍可能让其他连接看到尚未复制的数据，切主后有丢失风险。

具体场景：A 发撤权，主库已记录 R，备库暂停 replay；驱动超时取消 COMMIT 等待；并发连接能见 R。若接口依据主库存在 receipt 或后续同键重放立即答“撤权已确认”，旧主故障、备库切主却可能没有 R，旧授权复活。反方向也一样：本地尚未稳定复制的新 grant 一旦被读路径使用，随后故障会使已泄露数据无法归还。**不应把 SQL 返回、客户端 timeout、主库查到 row 或 standalone fallback 等价为 quorum confirmed**。

建议：
- 明确 local committed / replication confirmed / client receipt 三个阶段。异常进入 pending/unknown，绝不猜测回滚或生成第二个命令。同一幂等键与 payload 指纹可查询权威结果；同步确认要校验符合当前拓扑与 timeline 的持久副本已应用对应授权版本/receipt，而非仅查主库或观察一般复制延迟。对高风险授权，包括 grant、revoke、publish、close，未确认状态阻断有关新访问与写入；可保守阻断整个租户直到恢复确定性，不能让未确认 grant 先授权数据。需有持久确认前缀/外部 fence（或保守全局停写加独立确认），不是另一个可能同样丢失的本地布尔标志。已确认 receipt 不被后续 failover 回退。撤权取消等待后若缺失记录，先隔离受影响租户，对照独立确认记录恢复撤权意图或人工复核，而不是静默允许旧权限。
- 固定并校验同步策略及有效 standby；无可用同步副本拒绝高风险确认，不能自动落回 async。故障切换必须先以可验证的主机/网络/存储隔离防止旧主继续服务，不仅改 DNS/端点。[Patroni 3.3.11 watchdog](https://patroni.readthedocs.io/en/rel_3_3/watchdog.html) 有明确的领导租约终止和 watchdog 要求；可作为成熟 HA 思路，不据此断言部署已采用 Patroni。网络分区、旧主 pause 后恢复、连接池持旧连接确认的实际测试必需。当前两节点同宿主不代表故障域独立；应选择严格停写或第三故障域的同步副本/仲裁（仲裁节点不替代数据副本），同步 HA 也不能代替独立灾备。
- 接受同一权威数据库事务内“先取稳定锁、再发独立 READ COMMITTED 查询、再写”的原则。[PG16 事务隔离](https://www.postgresql.org/docs/16/transaction-iso.html) 支持每条语句取新快照。确保身份/策略变更、授权/关闭/发布所有入口遵守相同锁（不能用单一 SQL join 先读取旧依据，等待锁后继续旧快照；不能在第二连接读取/验证后另写）。需要证明没有旧二进制、管理员脚本或不同 schema 的入口绕过。测试锁等待在策略读取之前发生；禁止在持锁期间发模型请求、远程读取或长下载。跨资源细分锁先证明上游 identity/tenant revoke 与下游 grant/资源写可串行，建议保持 tenant epoch 作根屏障，内层资源/授权 scope 按稳定序加锁；不以 cache 或 watch 作为权威。
- 过期时间：记录已观察到的过期事实/时间下界有利于防回拨，但不能证明没有观察到的 grant 未过期；时钟不可信或落后于权威下界时 fail closed；失去可信时间恢复需明确同步来源和偏差阈值。测试暂停、回拨、前跳、边界等于 expiry、主备时钟差。已经撤销/过期的授权不得因重启、时间修正或重新委托而恢复。

## 四、对象提交、独立检查点与恢复

C011 将暂存内容与授权引用分开，方向正确。非同一数据库对象库不能与 PG 自动原子提交：需要先不可变写入并验证两份恢复所需对象（对象版本/digest/长度/tenant 命名空间或明确存入事务的恢复 bytes），DB 中一起提交引用、审计及授权；上传成功事务失败仅产生孤儿，不等同发布；若提交已确认而对象丢失/内容不匹配，拒绝读取，按持久恢复副本补回并复核，不回落到旧目录快照。全局 CAS 摘要可物理去重，但不等于租户读权限；错误状态不要泄露其他租户是否拥有同 hash。GC 与领取/reference 增加要序列化，cleanup 对旧对象/租户版本有界；撤权不要求删除审计，而是阻断未授权读取。

独立检查点不是只留一个最新 hash。建议受控独立保管域至少保存：cluster identity/root generation 与 timeline、权威策略和身份/授权 epoch 的已确认前缀及签名摘要、可恢复的变更记录/WAL/对象 manifest 和备份身份。关键问题是**谁知道它是最新已确认版本**。同一运维主体可以同时恢复主备与检查点到旧版本则仍有 C010 共同回退风险。候选：[S3 Object Lock](https://docs.aws.amazon.com/AmazonS3/latest/userguide/object-lock.html) 的版本级 WORM 保留与治理/合规模式（2026-12-30 核对），可用于独立保管目录/签名收据；并不自动证明哪一项最新，写入权限、信任根、检查点顺序及独立管理必须另证，也有保留/删除合规与成本约束。并非建议立即使用公有云，企业可用独立见证与受控归档替代。若希望全域 RPO=0，不能只定期把最新指纹异步导出，须在对外确认之前有相应的独立持久依据；否则明确 RPO 和高风险恢复冻结。旧 checkpoint 签名有效不表示可恢复现态。

[PG16 pg_verifybackup](https://www.postgresql.org/docs/16/app-pgverifybackup.html) 验证备份 manifest、文件和需恢复的 WAL，不代表成功恢复或最新业务状态；[PG16 PITR/Timelines](https://www.postgresql.org/docs/16/continuous-archiving.html) 可从旧备份重放到特定位置，也可能恢复到撤权前。开放前需验证实际恢复出的 identity/策略/授权前缀与独立可信检查点、对象 bytes、WAL 连续性与 timeline，并重建同步 standby、关闭旧主路径、清理过时浏览器与 Worker generation。缺失身份库时拒绝重建默认账号是正确方向；不得以同 issuer URL 的空 Keycloak 或重建初始账号冒认过去身份根。全域权威数据不足时保守隔离，带外恢复需独立授权，不能用增加版本号假装找回丢失撤权。

## 五、最小跨边界验证（建议，不是本地测试报告）

| 实验 | 验收断言 |
|---|---|
| E1 身份与代理 | 同名/邮箱及不同 issuer、错误 audience、expired token、A/B 换号；服务 token 直接访问用户 Session、修改 grant scope、用其他租户/旧 loginGeneration 重放均应拒绝。Keycloak audience 放宽配置作为负例，验证实际拒绝路径。用户/Agent 双身份与委托证据可审计，登录成功不自动拥有工作内容。 |
| E2 业务入口闭环 | 人工在 Edge/WebKit 多 tab 发起、确认指定快照、委托、验收；在 A 下载/交稿中切换 B，旧流/预览/晚到响应不显示给 B；撤权后复用保存的 URL、Range/重连、旧 Inbox/Artifact/Task、重新委托旧 grant，均拒绝或只允许受限审计/清理。已交付字节不声称撤回。独立测试人员用未知合成样例按业务预期做盲验，避免固定答案；单场景验证不推导通用 Agent 能力。 |
| E3 同步确认取消（首选） | 暂停 standby WAL replay，在主库 COMMIT 同步等待时取消/断连接，分别对 grant、revoke、publish/close 注入；从另一连接查到本地 receipt 再 exact replay，必须不误确认或使用未确认 grant。将旧主隔离并切换到备库：所有已对外确认的撤权都保持，pending 状态按权威重新核对或拒绝；没有第二条操作事实或 stale success。同步配置空/改成 async 亦须阻断高风险确认。 |
| E4 外部 IAM 与本地撤权 | 两顺序触发身份禁用及本地 grant 撤权；在 introspect 成功后、授权事务前、对象流启动前固定 barrier；证明本地已确认撤权后的新请求无成功授权，外部 IAM 传播窗依据明确合同且不可用时 fail closed。过期等于边界、时间回拨与重启不复活已过期 grant。 |
| E5 跨主机与锁细分 | 两 Java 节点放到不同故障域，隔离/暂停旧主后提升、旧主恢复及持旧连接尝试写；新主只接受当前 epoch，禁止双主。对 tenant lock 和候选拆分方案固定同/不同资源竞争、上游撤权与派生 grant/项目关闭双顺序；结果一致、无越权/死锁；记录同步确认与阻断时延。 |
| E6 灾备及对象 | 两对象库分别丢失/摘要不符、暂存完成后 DB 失败、DB 确认后对象丢失、GC 与新引用竞争；只恢复相符版本，未授权不可读，孤儿可回收。主备+身份+对象回退到 R 前；独立最新依据在则恢复完整真实撤销才可开放，不在或 WAL/清单断裂则停写。备份校验与一次真正恢复两者都要通过。 |

## 六、兼容、运维和成本的放行门槛

新 OIDC/workbench 模式与旧 fixture 令牌明确定界；强模式不得因 IdP/备库/信任表失败而落回旧无网络容器或静态凭据。旧 M20–M24 历史可按原契约查询，强模式需显式选择并重建身份映射与当前授权，不伪造历史登录。PG14/18 旧回归不替代工作台 PG16.16 + Keycloak 26.8.4 的集成/升级验证。两组数据域实际是否同一权威可写事务需取得 schema/事务代码与原始证据验证，且任何跨库实现不冒充同库。持久化审计中仅保留必要 subject/actor 标识、版本与证据摘要，不存 token/key 或完整私有会话。

比较可选路线：单库 tenant 串行（优先正确性）；按资源细分、带全局 epoch 屏障（实测高争用才优化）；多故障域强同步 + 独立确认/灾备（更强保障但牺牲分区可用性与延迟）。测 Keycloak introspection p95/p99/QPS、租户锁等待、WAL 写入/重放 lag、quorum 确认 p95、pending 命令数、未知状态恢复时长、失效链接拒绝率、对象双写/归档容量和恢复 RTO/RPO；不把报告的 64 次竞争或 10 步操作外推为生产性能。每批次恢复演练记录最新可信 receipt 与实际可恢复点的差，不能在无证据时用零 RPO/RTO 宣称已达标。

**结论与建议顺序：** 先用 E3 证明等待同步复制被取消的边界，再用 E1/E2 验证实际用户与会话隔离，随后 E4/E5/E6 扩展真实身份传播、跨主机与独立灾备。M25 的工作台模式值得继续，C010 推荐的同库权威方向是明显进步；但目前不具备跨主机强撤权及全域恢复的独立实证。只提交评审，不改代码、不发派生问题。
