# R009 · 跨 Workspace 结果交付的撤权线性化点（2027-01-02）

- 独立新增公开证据：[Qwen Code v0.36.0](https://github.com/QwenLM/qwen-code/releases/tag/v0.36.0)（2027-01-01，release commit 1e305e2），[PR #23367](https://github.com/QwenLM/qwen-code/pull/23367) 2026-12-31 合并。相比 [C028](./C028-review.md) 对 0.35.1 的目的端受理台账和未知发送的评审，此次实际 Hosted Harness 串起交付，源码与测试可区分「结果复制」与「通知/消费」。不修改 C028，不将一次受理等同一次授权披露。
- 项目公开基线 [M20](https://github.com/bzhang870520/agent-poc/tree/fd0de19ab37cffa5be697be19ecceed2730aa895)，[PR#21](https://github.com/bzhang870520/agent-poc/pull/21) CI [52504965208](https://github.com/bzhang870520/agent-poc/actions/runs/52504965208) success（今日复核，未见更晚远端里程碑）。本地 M30-C 仅开发侧报告；不推断它使用 Qwen 的实现或已发现缺陷。main 基线 0e6536315b7ed88122fe2cd1adceb9c1cbca4159。

## 1. 已核验固定源码 / 维护者证据

- [设计 §4.1/4.7](https://github.com/QwenLM/qwen-code/blob/v0.36.0/docs/design/2026-12-29-managed-cross-workspace-delegation.md#47-relay-and-result-delivery)（blob 1a0c33d316121c28613ae85a2780f9adc2e83e0d，L367–383）约定源 A 的 owner 与 actor 在复制前仍需有目标 B 的读权限；批准展示源会话可读者也能读取复制结果。明确声明最后权限检查与复制/acceptance 不是同一事务，夹在中间的撤权不会阻止已开始复制，重试复制再检查。复制完成后 result 已属于 A，后续重试 acceptance 不检查 B 权限。功能默认关闭；这是特定产品交付模型，不是通用企业承诺。
- [SessionDelegationRelay.java](https://github.com/QwenLM/qwen-code/blob/v0.36.0/packages/managed-agent-server/control-plane/src/main/java/com/alibaba/qwen/code/managedagent/session/SessionDelegationRelay.java#L257-L313) blob 6c82a0f47da5b08c11efb35300a4e44684e20014：complete 先 mayReceive（分别读取源 owner 和 actor 对目标 Workspace 的权限），再读取 terminalResultText、构造 commit_result、调用 Harness，之后 deliver 标记 delivering、accept/mark_accepted、finish。L199–218 的 settled 分支直接 deliver。两次 canRead 乃至实际复制同样不被共享事务保证。结果字节上限检查不是数据授权；通知提交不等于第一次复制。
- [SessionDelegationRelayTest.java L111–148](https://github.com/QwenLM/qwen-code/blob/v0.36.0/packages/managed-agent-server/verification/src/test/java/com/alibaba/qwen/code/managedagent/session/SessionDelegationRelayTest.java#L111-L148) blob bbee6255a080a1aa5844fd190ca3a5e9bb2a1af3：一项在复制前撤 owner/asker 权限，断言没有 commit_result 与结果资源；另一项预置 accept 失败，记录 settled/delivering，撤 owner 对 B 的读权限再执行，断言 accepted/done。这明确区分复制完成前后；未证明最后检查与 commit_result 之间无竞态。源测试是产品契约的正反例，不意味着所有读者及后续用途的当前授权都会由 B 重新核验。
- [HostedSessionDelegationIT.java L216–252](https://github.com/QwenLM/qwen-code/blob/v0.36.0/packages/managed-agent-server/verification/src/test/java/com/alibaba/qwen/code/managedagent/HostedSessionDelegationIT.java#L216-L252) blob 42f31729fa02021c88229badb22786b3caa23c44：丢掉 dispatch 的首次回答，重启 Harness/Spring，断言一个委托结果以及总计两个 Session（源与目标）；脚本模型、合成文件。PR 报告真实进程验证与 H2/MySQL CI 新用例；并非真实 External Workspace 等待路径或跨独立安全域证明。未自行运行测试。

## 2. 企业设计推断：结果的三条边界

- 目标原始受理/执行 receipt 证明流程，不授予数据读取权。必须决定数据所有者授权的是一次不可撤回的结果转移，还是在当前授权下可动态撤销的访问。前者应定义真正交付点、接收 audience/对象/用途和授权直到该点；已经实际披露内容无法追回。后者不能提前复制明文到普通 Session/模型/通知/日志后再依赖通知层检查。
- 独立目标与源控制面之间没有天然共同事务。较严格替代：目标持有受控引用，源记录非敏感的完成回执；由目标在每次受权解引用（包含模型输入、下载、通知投影）判断当前授权与原 grant incarnation，或者授权策略服务与交付资源同一可证明提交边界。若要求立即撤销而目标不可用、授权代际不明、不能建立共同提交点，先拒绝披露，保留原单状态，不重执行。短期 token/租约只界定撤销延迟，不能承诺瞬时撤销。权限与证明细节最小化，审计也不得泄露结果。可选择明确的复制即转移策略，但必须限定获准接收者、用途、再传播与保留，不能把源 owner/actor 有权就推导源所有现在或未来成员有权。
- 要求编排层/目标明确「已知完成但无权获取结果」而不是标记执行从未发生；外部未知效果仍用 C028 原单查回。缓存、重启、`sent` 通知与等待路径使用相同权限语义；为每个独立传输点记录版本与实际可见性。运维权衡是解引用延迟、可用性、权限审计、受控大文件引用和缓存回收，非简单追加一次 check。

## 3. 最小可复现实验（待 Codex，合成两 Workspace、fake model，无真实外发）
1. B 接受一次并完成，持有唯一合成结果标识；A 不允许默认读取完整结果。分别设 barrier 在最后权限检查前、检查成功后但复制前、复制后通知前。撤接收者读权限后恢复，捕获实际 resource/model prompt/通知/Artifact GET 可见性而非只看 Task 状态。前两组在严格“交付时仍有权”策略中不应出现明文；第三组区别真正已转移授权不可追回与仅持可撤销引用应禁止新读取。测试 A 与 B 的受理数始终1。授权不撤、读取者/用途合法为正对照。
2. 复制前、复制后、accept/通知前分别注入崩溃并重启；重复 accept 只能结算同一原单，无重复执行或重复通知；若特定授权允许复制转移，已复制与从未复制需有持久证据，不以 UI 通知推断。撤掉原 grant 再授新 grant，原引用不得自动恢复披露。新增 A 会话成员但无目标授权时，验证受控引用不被其读到；若产品明确允许已转移结果由 A 成员读取，要求这属于已审批的 audience/用途规则，不混作跨组织安全证明。
3. 记录源/目标独立控制点、实际调用数、权威版本、结果可见字节和历史 receipt；用单独合法读作活性对照，禁止在授权缺失时切换其他供方规避。量化追加往返、失败闭合、授权变化到实际可见性延迟与重启恢复成本。

**缺口：** 本次为新版本设计、固定源码与测试的静态对照，尚未验证 agent-poc 运行时、真实身份服务、外部部署或竞态实际时间窗口；建议将三处人工屏障用于未来独立接收者/用途验收，保留当前架构与 C028 的受理查回策略。
