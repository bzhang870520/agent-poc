# R008 · 同一 Session 清空上下文的并发语义（2027-01-01）

- 研究基线：[agent-poc M20 fd0de19](https://github.com/bzhang870520/agent-poc/tree/fd0de19ab37cffa5be697be19ecceed2730aa895) 的 [pom.xml](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/pom.xml) 中 AgentScope profile 固定 agentscope-harness 2.0.5；[PR #21](https://github.com/bzhang870520/agent-poc/pull/21) 的 CI [52504965208](https://github.com/bzhang870520/agent-poc/actions/runs/52504965208) 已成功，今日未见新远端里程碑。当前 main 已核验至 03f80d249de8661135375e02530da74ccf900344。本地后续实现未公开，不能判断其是否存在此竞争。
- 与 [R003](./R003-2026-12-29-session-checkpoint-storage-gc.md) 的存储格式/GC、[R007](./R007-2026-12-31-semantic-replay-compatibility.md) 的升级重放、[Q001](./Q001-2026-12-29-cross-harness-recovery.md) 的外部效果恢复分别是不同问题。本条专门考查运行时内同一 Session 的清空操作与并发版本冲突；这不是新发布新闻、不是仓库缺陷报告。

## 1. 原文与源码事实

[AgentScope Java v2.0.5](https://github.com/agentscope-ai/agentscope-java/releases/tag/v2.0.5)（2026-11-14，release commit 5df96ea）源代码 `ReActAgent.java` blob `cfa4e7c167cecff410172cb2d23a0dbba9012159`：
- [clearContext](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/agentscope-core/src/main/java/io/agentscope/core/ReActAgent.java#L4838-L4889) 按 user/session 定位；若有持久状态，重新加载并记录版本，清空消息与摘要后立即保存。保留 Session 标识及非对话状态（权限配置、计划、任务、工具状态等）；文档要求在当前调用完成后执行，并不取消正在执行的调用。
- [saveAgentState](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/agentscope-core/src/main/java/io/agentscope/core/ReActAgent.java#L4996-L5005) 把当前缓存状态、已知 slot 版本和当前消息数传给 [persistAgentStateCas](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/agentscope-core/src/main/java/io/agentscope/core/ReActAgent.java#L535-L650)。后端不支持版本时直接保存；版本冲突时，OVERWRITE 无条件写入传入状态，FAIL 抛异常，APPEND_MERGE 读取最新状态、只追加本地新消息后再比较版本保存，并将合并后的消息同步回本地缓存。合并分支还以传入状态设置权限上下文。[Builder](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/agentscope-core/src/main/java/io/agentscope/core/ReActAgent.java#L5475-L5484) 默认 OVERWRITE，并建议启用分布式 Session turn gate 时选 FAIL。
- [PR #2499](https://github.com/agentscope-ai/agentscope-java/pull/2499)（2026-08-03 合并，开发版本 2.0.1-SNAPSHOT）引入此 API。v2.0.5 [ReActAgentPerSessionStateTest](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/agentscope-core/src/test/java/io/agentscope/core/agent/ReActAgentPerSessionStateTest.java#L370-L460) 包含目标 Session 隔离、JSON 文件后端重新加载最新状态、清空后保留 plan mode 的顺序测试；引用的这些测试并未在 clear 读版本与写 CAS 之间插入另一写入者。

## 2. 条件性反例（静态推断，未复现实测）

假设两个独立 Agent 实例、相同的 user/session、支持版本比较并对状态序列化隔离的共享后端，且没有覆盖 clear 操作与另一个写入者的同一互斥/栅栏保护。A 加载 v1 后准备清空，B 在 A 的加载与提交之间已经持久保存 v2（新消息及摘要、更新后的 plan marker）。A 再提交：

| 冲突策略 | 该代码路径可能产生的结果 |
| --- | --- |
| APPEND_MERGE | A 清空后的消息数为 0，没有可追加 suffix；合并读取 v2 保留其消息与摘要并保存，回填新消息到 A 的缓存。clear 可能正常返回，却未建立可核验的清空边界。该分支也将 A 的权限上下文写入最新 baseline；需另外检查是否回退了 B 的更新，而不是假定权限存储与业务授权相同。 |
| OVERWRITE | 以 A 的旧状态（仅已清空对话）无条件写入，可能丢失 B 的较新非对话状态。 |
| FAIL | 显式冲突，而非声称成功；调用者仍需处理陈旧缓存、恢复与是否重新发起清空。 |

若应用始终使用覆盖所有写操作的 Session 串行化或根本不提供并发 clear，该时序可能不可达；非版本化或同引用内存后端也不是上述 CAS 反例的有效实验对照。未断言任何当前已部署系统有缺陷，未把 Harness 的 permission mode 当控制面 PEP，未把上下文清空当物理删除或外部取消。

## 3. 控制面建议与最小验收（待 Codex 执行）

- 将暂停/取消执行、开始新业务 Session、clear model-visible context、撤销授权、删除物理记录分成明确操作。若同 Session 内允许清空，应有操作授权、预期代际和确定性的提交边界；旧 lease 或旧 checkpoint 不得在成功后重新填回已清除的投影。权限、审计、共享 Workspace 仍各自受独立管理。
- [M20 原生恢复测试](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/agentscope-test/java/io/agentpoc/AgentScopeHarnessIntegrationTest.java#L112-L176) 已验证跨 JVM/CP 重启的 checkpoint、旧 lease 拒绝及恢复调用数；不能由此推断两个活写入者并发清空也安全。保留当前 opaque checkpoint，不因本研究引入新的存储或降级版本。
- 合成 fixture：共同 Session A 起始为 OLD/summary S1/plan p1，另一独立 Session B 与共享文件 F 使用不同 marker。不用付费模型或业务数据。两个独立进程/实例接真实版本化、序列化存储或可控等价 store，在 clear 加载 v1 后设置 barrier；另一个写入者提交 v2 的 RACE/S2/p2 及合成权限状态 marker，再释放清空 CAS。逐一运行三种策略并观察返回值、冲突/提交版本、第三实例重载后的消息、摘要、plan、权限 marker 及下一次 fake-model 捕获的实际上下文。
- 成功语义须明确：若清空在 v2 后串行化生效，它不能以旧 p1 覆盖 p2，也不能默默把应排除的消息暴露到下一次模型；若预期版本冲突，则明确未完成、不给出清空成功凭据，重载后由上层按操作语义决定。若允许清空后新的合法消息，它们须能按代际与旧历史区分。两种顺序（clear 先提交/写入先提交）均测；无冲突顺序用例作正对照；Session B 和共享文件 F 不受影响，当前访问仍独立核权。
- 先验证是否存在清空需求及同一 Session 多写入入口，再决定互斥、显式 CAS 冲突或另开 Session；不能仅切换默认 conflict policy 就宣告解决。记录等待时间、冲突率、旧投影再现次数（要求 0）、误清空、非对话状态丢失及额外存储；对长期保存/删除另设保留策略。

**证据缺口：** 本次仅核对固定版本源码、顺序测试和公开项目依赖；没有运行 AgentScope 并发实验、没有访问真实数据、没有改动 agent-poc 代码。建议在需要多 Worker 共用 Session 或支持同 Session clear 时纳入验收，不以此推导所有后端或版本的行为。
