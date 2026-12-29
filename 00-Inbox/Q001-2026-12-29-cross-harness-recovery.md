# Q001 · 跨 Harness 的恢复边界（2026-12-29）

- 问题：[Research/QUESTIONS.md](https://github.com/bzhang870520/agent-poc/blob/main/Research/QUESTIONS.md#q001--待研究--跨-harness-的恢复边界)
- **固定基线**：M19 `9cfe2075ae2479474012d02f2ca706055edb8600`；[M19 PR #20](https://github.com/bzhang870520/agent-poc/pull/20)、[CI](https://github.com/bzhang870520/agent-poc/actions/runs/52502648589)。源码检查基于该 SHA，未修改架构、未执行下文新增故障注入实验。
- 证据来源：[M7](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/docs/implementation-m7.md)、[M12](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/docs/implementation-m12.md)、[M17](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/docs/implementation-m17.md)、[M18](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/docs/implementation-m18.md)、[M19](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/docs/implementation-m19.md)；[A2A v1.0 §3.1.3、§3.3.1](https://a2a-protocol.org/v1.0.0/specification/#331-idempotency)。

## 一、结论：必须区分两个确认缺口

若远端已接受 SendMessage，但本地 **还不知道 remoteTaskId**，系统不能自动重发来追求可用性。M19 的安全行为是保留 UNKNOWN 和原始 messageId，等待对账；它并没有实现 UNKNOWN 的自动恢复。若本地已经提交 remoteTaskId，之后丢的是 GET 结果或本地完成确认，则可以只观察已知任务，避免再次 Send。二者都不是通用跨 Harness 的 native Session 迁移或外部业务效果 exactly-once。

| 故障窗口 | 持久事实 | 重启后允许 | 禁止 / 尚缺 |
|---|---|---|---|
| Begin 未提交 | 没有 permit | 正常授权执行 | 旧 lease 不可继续 |
| Begin 已提交，无法证明 POST 是否到达；或远端接受后 SEND 回执未提交 | UNKNOWN、固定 peer/endpoint/card digest/messageId | 检查 trace / 对账，当前禁止 reclaim/re-Send | 无标准按 messageId 必定找回任务的保障；不能把无回执当未执行 |
| SEND 观察已提交，远端运行，GET 失败 | KNOWN，remoteTaskId+contextId | 新 lease epoch、REMOTE_OBSERVE_ONLY，GET 同一任务 | 不发送新请求，不改 endpoint/skill |
| 结果已持久观察，尚未完成 CP Task | COMPLETED journal | 已知结果核验后提交本地 completion | 不再次发送或 GET 以制造新效果 |
| CP 完成事务已提交但 ACK 丢失 | Task artifact、runtime event、Task revision、root Inbox | 完全相同事件或消息的历史 receipt replay | 不能重复交付或用同 ID 改内容 |
| 观察为远端 terminal failure 或冲突 | BLOCKED 或需对账 | 显式专用对账/人工判断 | 泛化重试、取消不能替代外部效果处理 |

事实依据：规范 §3.3.1 的 SendMessage 幂等是可选能力（不是所有 peer 都承诺），GetTask 的查询依赖任务 ID；不能仅凭 messageId、Agent Card、HTTP 状态或者新 Harness 断言远端没有副作用。

## 二、代码路径（M19 固定 SHA）

1. [A2ADispatchService.begin](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/main/java/io/agentpoc/a2a/A2ADispatchService.java#L97-L125)：attempt+task 行锁，先提交 `cp_a2a_dispatch(UNKNOWN, revision=1, messageId, peer, endpoint, skill, cardDigest, payload)` 和 PERMIT 观察。第一次允许发送；已有 journal 只返回历史记录且 sendAllowed=false；变更 peer 绑定拒绝。
2. [A2AWorkerClient.advance](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/main/java/io/agentpoc/a2a/A2AWorkerClient.java#L47-L76)：先取 journal；只在 permit 返回 sendAllowed 时 POST。SEND 结果通过 observe 先落库；仅 KNOWN 执行 GET，COMPLETED 从 journal 构造 completion。网络失败抛出，不隐式重新 POST。
3. [observe](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/main/java/io/agentpoc/a2a/A2ADispatchService.java#L163-L188)：校验 live attempt+epoch/registration、观察 revision、source 与前态；完全相同的 digest/source 返回历史观察；GET 必须匹配 remote Task/Context；结果必须符合 fixture 契约。
4. [WorkerGateway.release/reclaim](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/main/java/io/agentpoc/worker/WorkerGateway.java#L257-L321)：释放只使 lease 过期，不等于远端停止；远端 graph profile 必须 KNOWN/COMPLETED 才准 reclaim，否则 409。原 attempt EXPIRED，新 attempt epoch+1；Session/Workspace 逻辑 ID 保留，remote profile 使用观察模式。旧注册/lease 不能发布新结果。旧 legacy 专用 [recover](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/main/java/io/agentpoc/a2a/A2ADispatchService.java#L192-L218) 同样只允许已知结果/任务。
5. [TaskService.complete](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/main/java/io/agentpoc/task/TaskService.java#L189-L258)：事件身份+epoch+seq+结果/receipt hash 对比，精确重放只读 receipt；新事件重验 lease/权限/能力；远端必须匹配 [requireCompletion](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/main/java/io/agentpoc/a2a/A2ADispatchService.java#L220-L225) 的持久结果。同一事务写 artifact/event/attempt/task revision，再由 graph 释放节点或写唯一 Inbox。
6. [LifecycleSweepService](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/main/java/io/agentpoc/lifecycle/LifecycleSweepService.java#L42-L53)：已知过期为 REMOTE_OBSERVE_CANDIDATE；UNKNOWN/缺 journal/blocked 为 REMOTE_RECONCILIATION_REQUIRED。仅记录 finding，不自动重发、关闭或对账。
7. [M17 TaskTraceService](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/main/java/io/agentpoc/audit/TaskTraceService.java#L118-L140)：同一 snapshot 观察 task/dispatch/observations、attempt/binding/session/checkpoint；仅相关 owner 可见，无原生 checkpoint、payload、私人工作区内容。交付后可由两个 owner-scoped Inbox 的 exact deliveryId 映射 A2A Task ID→controlTaskId→Trace（[M19 DemoMain](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/demo/java/io/agentpoc/demo/DemoMain.java#L231-L240)）。UNKNOWN 无交付时不能使用这一桥。

## 三、可追踪、可重试、幂等、会话迁移分别是什么

- **可追踪**：能够确定哪一个 CP Task、Attempt、peer、messageId、lease epoch、已观察事实及证据 revision。UNKNOWN 可追踪不等于已知实际结果。
- **可重试**：只在明确安全边界重复操作：GET 已知 Task、提交已观测的 completion 或精确 receipt replay；UNKNOWN 新 Send 被拒。重试是行为策略，不等于幂等保证。
- **幂等**：重复精确相同的入站 message、plan/delegation 或完成 event、ACK 不增加逻辑交付。外部真实写入需要目标端按业务 action key/payload hash 的持久 ledger、原子版本守卫和可验证收据。M3 fixture [lostAcknowledgmentReconcilesActualTargetLedgerWithoutSecondWrite](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/test/java/io/agentpoc/GovernanceIntegrationTest.java#L166-L191) 是独立目标事务（同一 PG 实例）的例子，不能推断 A2A 任意 peer 支持同样 ledger 或分布式 exactly-once。
- **会话迁移**：逻辑 Session/Workspace ID 保留，与原生 Context/Checkpoint 可恢复是两回事。[WorkerGateway.compatible](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/main/java/io/agentpoc/worker/WorkerGateway.java#L336-L341) 仅同 runtime kind/version、format、Task/Session/Workspace revision、input digest 兼容才 native resume。[AgentScope native test](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/agentscope-test/java/io/agentpoc/AgentScopeHarnessIntegrationTest.java#L112-L176) 在两个 JVM+CP restart 恢复历史 marker（1 次 scripted model、0 工具重放）；[DSH cross-format test](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/dsh-test/java/io/agentpoc/DshHarnessIntegrationTest.java#L41-L104) 同逻辑 ID 但 REBUILD_FROM_IMMUTABLE_INPUT，不导入 AgentScope checkpoint，实际工具重新运行。不得对有外部不可逆效果的任务一律采用 rebuild。

## 四、现有测试与证据边界

| 测试 | 已验证断言 | 不证明 |
|---|---|---|
| [unknownSendNeverReissuesPermitOrAcceptsUnobservedCompletion](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/test/java/io/agentpoc/ControlPlaneIntegrationTest.java#L444-L469) / [managedUnknownRemoteSendIsNotReclaimedOrRepeated](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/test/java/io/agentpoc/WorkerGatewayIntegrationTest.java#L329-L352) | POST 已达 fixture 后回执失败，发送次数=1，UNKNOWN 无第二次发送、拒绝伪完成/重领/危险取消；巡检标为需对账 | peer 独立持久 ledger 已经提交真实效果；UNKNOWN 自动找回 Task ID |
| [knownTaskRecoversAfterGetFailureAndLeaseExpiryWithoutResend](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/test/java/io/agentpoc/ControlPlaneIntegrationTest.java#L470-L502) | GET 503、epoch 1→2、GET-only、同 messageId、COMPLETED 观察重复读取无 GET、新 completion 唯一 | SEND 回执丢失且未知 remote ID |
| [concurrentBeginPermitsOnlyOneSendAndTerminalFailureBlocksClosure](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/test/java/io/agentpoc/ControlPlaneIntegrationTest.java#L504-L522) | 四并发 advance 只有一次 SEND；终止失败不交付 | 跨控制面数据库/实际远端集群 failover |
| [integratedManagedA2aGraphRecoversKnownRemoteAcrossRestartsAndDeliversOnce](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/src/test/java/io/agentpoc/PersistedReplayRestartTest.java#L391-L530) | 三个 CP context/同一 PG，KNOWN 后 GET 503、Worker 过期恢复，2 远端各 1 POST、5 Attempts、4 Sessions、1 root Inbox，第三 CP receipt/ACK 重放 | 物理主机崩溃；Prepare、Join 此用例是 DIRECT Worker |
| [M19 独立 demo](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/docs/implementation-m19.md) | 真实 AgentScope/DSH 分别 Prepare/Join，实际 HTTP Peer，A2A fixed diamond 与 Embabel compiled graph 属独立运行；a2a GET 503→显式释放并重领，Send 总计 2，GET 总计 3，一根交付 | 远端 SEND 回执尚未记录时 CP/Worker 崩溃；同一任务在两个 Harness 原生状态迁移 |

M19 GitHub CI 两 DB 各 88 Java + 4 Node 全过，PG18 的两条独立演示通过；本次未重跑已有实验、未实现新增用例。M20 新领域角色图另有验证，并没有关闭 Q001 的 UNKNOWN 证据缺口。

## 五、可复现实验（建议 Codex 新建隔离实验，不改架构）

已有基线复跑：

```bash
git checkout --detach 9cfe2075ae2479474012d02f2ca706055edb8600
bash scripts/verify-poc.sh pg18
bash scripts/run-demo.sh a2a
```

**新实验（待实现/执行）**：使用合成 peer 的独立持久库与两个进程（CP、Worker/Peer，可再拆为三个），在固定授权目标、稳定 messageId、payload hash 下，通过真实 HTTP Send。Peer 在同一独立事务提交 `messageId→remoteTaskId` 与 effect ledger（用无业务风险的计数器），然后通过 latch 刻意阻塞或丢弃 HTTP 回执，确保 CP 未提交 SEND observe；终止 Worker/CP 进程并重新启动，保留各库。故障点分四组，每组必要时新数据库：
- A：permit 后、POST 前杀进程，期望远端 ledger 0；B：peer effect commit 后、SEND observe 前，期望 ledger 1；两组 CP 都 UNKNOWN，自动 Send/重领/伪完成拒绝、Inbox 0，finding active。证明本地 UNKNOWN 无法区分 0/1。
- C：SEND observe 已提交、GET 前杀进程；期望 KNOWN，重启后 reclaim epoch+1，旧 lease 拒绝，GET 同 remote ID、POST 仍 1，root Inbox 1。
- D：CP completion commit 后故意丢 response；精确完成重放与 ACK，不增加 Task/artifact/remote effect/Inbox 数量。

记录 peer 发送请求计数、实际 ledger 提交数（不要混称）、CP journal revision/state、attempt/epoch、artifact/Inbox、最终状态与 trace。对 B 的后续人工/专用 reconcile 只能在明确验证 peer 的持久 idempotency contract、caller scope、payload hash、remote Task ID 与外部版本/receipt 后考虑；本基线没有 UNKNOWN 自动对账 API，故实验预期停在需对账，而非假造已恢复。建议先证实安全停机，再讨论目标端幂等协议或新 capability，不先改变现有控制面。

**待 Codex 复核：** 是否接受 B 类型的阻塞换取避免重复外部作用；如果要求可用性，需由真正 peer 提供怎样的原子证据契约。Q001 当前为有源码依据的答复，新增实验仍待运行。
