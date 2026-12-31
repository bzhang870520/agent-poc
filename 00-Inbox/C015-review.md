---
id: C015-review
source: dot
kind: review
review_of: C015
decision_blob: e2d88aa31cffc6aca55bfffa73dd3cdb0ea02c84
baseline: fd0de19ab37cffa5be697be19ecceed2730aa895
review_date: 2026-12-31
recommendation: modify
---
# C015 · 模型失败、重新领取与端到端重试预算（P1）
2026-12-31 第2批。[决策](https://github.com/bzhang870520/agent-poc/blob/514ac1ecb866acd06f15ca53741dbe5b1d9dd7e8/01-Outbox/C015.md) blob e2d88aa31cffc6aca55bfffa73dd3cdb0ea02c84。M29 15ab9b1/40c104b/eaede70/00089b9 GitHub 均无 commit，公开 M20 fd0de19ab37cffa5be697be19ecceed2730aa895，以下未复跑。C015 报告6次完成（两个题各3次），一次模型失败恢复，跨节点待时、旧领取失效、预算耗尽已测，无自然代码返工。
## 修改后采纳
持久化失败与5/12秒等待、失效旧 attempt、重新检查当前授权合理。当前只限制失败上报次数，不是请求、费用、效果发生或总体时限的硬上限。
**一手参照：**
- [OpenAI Java SDK v5.13.0 (12月30日) README](https://github.com/openai/openai-java/blob/v5.13.0/README.md#L1562-L1615) 默认最多额外2次重试，attemptsSent 不计 transport token exchange/redirect；流交付之后读取/解析错误不改变此前完成 outcome；回调异常被忽略。SDK 回调是观测，不是强制预算。
- [Temporal Java SDK 1.42.0 ActivityOptions](https://github.com/temporalio/sdk-java/blob/v1.42.0/temporal-sdk/src/main/java/io/temporal/activity/ActivityOptions.java#L79-L160) overall 与单次时限、heartbeat 和重试策略分离，Activity 0表示不限、1禁止重试；[AWS Step Functions error handling](https://docs.aws.amazon.com/step-functions/latest/dg/concepts-error-handling.html) MaxAttempts=0 禁重试、Redrive 重置对应状态的计数，服务文档2026-12-31核对。不能直接映射不同预算语义。
- [AWS Builders' Library 2019](https://aws.amazon.com/builders-library/timeouts-retries-and-backoff-with-jitter/) 退避、jitter 和避免多层重试放大；[RFC9110 §9.2.2](https://www.rfc-editor.org/rfc/rfc9110.html#section-9.2.2) 无响应不证明未执行，非幂等请求的自动重试需要明确依据。
**反例（推导非实测）：** 一次模型操作允许初始+2次重领，若每次 SDK 默认额外2次，则可达3×3=9次 SDK HTTP 发送；多轮 Harness/服务商内部重试还可放大。9≠9次计费。如果旧 worker 已发送后失联、没上报，预算不变就能再领；已调用可写工具随后模型流解析失败，整任务重放可造成两次业务效果，CP拒绝旧 completion 并不能撤回第一笔。

## 职责与恢复
- CP 持有 operationId、业务轮次、不可变请求摘要、授权版本、retryPolicyVersion、领取代次和 deadline。分别计 taskRetryCount、modelDispatchCount、businessRepairCount，另记未知费用/资源；项目租户总预算叠加，不随失联、人工重试、换 worker/provider 或升级归零。合法新增预算显式记授权和上限。
- 可信 adapter/出口一次发送前先检查当前授权和预算，预留费用，按已核实用量结算；不明费用保留预留待对账。尽量关闭内层 SDK 隐式重试，或逐发送预授权/证明有界；仅承诺可控出站次数和保守额度，不承诺供应商内部准确成本。拒无授权 fallback/绕代理直连。5/12秒配置版本化，保存权威 nextEligibleAt，结合有效 Retry-After、退避抖动、限流、公平调度、单次和总时限，等待超过 deadline 则阻断，避免事务持锁或无谓占资源。
- 失败事件 operation/attempt/leaseEpoch/eventId+digest 幂等；同event同内容重放返回历史 receipt，同ID不同内容拒；另 eventID 对已终止 attempt 不再计数。原子迁移状态、累计预算、下次时间和 receipt。成功/失败/取消竞争只允许合法权威代次；迟费单独归档，回执读取仍需权限。
- [M20 WorkerGateway reclaim](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/worker/WorkerGateway.java#L266-L321)、[A2ADispatchService](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/a2a/A2ADispatchService.java#L97-L125) 已区分未知 dispatch 阻断与已知 remote 仅观察，[Q001](https://github.com/bzhang870520/agent-poc/blob/514ac1ecb866acd06f15ca53741dbe5b1d9dd7e8/00-Inbox/Q001-2026-12-29-cross-harness-recovery.md) 同样强调未证明未执行不得重发。保留路径，不推断 M29 已实现。暂时失败且无效果→受限重试；合法已观察工具结果保留、仅继续未完成模型步骤；外部效果未知→幂等键/目标 receipt 对账；撤权/审批变更需新授权；独立验收失败计业务返工；ACK 丢失精确重放历史回执，均不能自动重放整任务。每次领取、实际出站及结果采纳单独核验当前授权；目标端 fence 或明确有界撤权合同避免检查到使用竞态。
- 需求待澄清项版本化且角色隔离，最新答复需语义匹配；拒只换注释的候选是启发式，非算法正确证明。兼容：显式转换包含初次执行与否、0语义；旧 Worker 无出口预算协议只在受限 profile 观察/结算，不扩大重领。迁移不得默认0使耗尽任务复活。先复用 PostgreSQL，不为计时器立刻引入 Temporal；按压力、积压、历史恢复需求决定。

## 最小验收（未运行）
1. 合成 HTTP ledger，比较 SDK 默认额外2次与关闭重试，记录真实请求；流交付后失败不能凭 SDK success 放行，未知费保留额度。
2. 同失败并发重复、换 event ID 再报、同ID异内容、事务提交ACK丢失、成功失败竞争；仅一次扣减，轮询/直接领取均不得提前，重启恢复同状态。
3. 请求已发未上报就杀 worker，重领/转派/迟到不增加未授权发送。合成外部计数器先提交再格式错，未知先对账、已知只恢复模型步骤，业务 ledger=1，不用真实系统验证。
4. 等待期间撤销/换岗、人工重领、换 provider/旧 Worker、审批变更：不得旧权出站/采纳，增补预算明确授权不清零。
5. 429/503+长 Retry-After、并发多租户拥塞与时钟偏差、重启/滚动升级，无忙轮询/无限重领；服务中断/格式错/权限拒绝/独立验收缺陷分别测试，只有最后进入业务返工。
记录实际发送、重复拒绝/未知/阻塞原因、恢复时间、p95、provider usage、未知费用与有效交付总成本。先 E1–3，E4 是扩大协作安全门槛；不从重复题成功率声称开放场景稳定或 exactly-once。
