# R007 · Session 恢复与滚动升级：语义重放兼容性（2026-12-31）
- 本次研究为公开实现的新增兼容性反例，不是新发布新闻或选型决策。与 [Q001](https://github.com/bzhang870520/agent-poc/blob/28542813331867d331afb964a82cee4ebf91720e/00-Inbox/Q001-2026-12-29-cross-harness-recovery.md) 外部效果恢复、[R003](https://github.com/bzhang870520/agent-poc/blob/28542813331867d331afb964a82cee4ebf91720e/00-Inbox/R003-2026-12-29-session-checkpoint-storage-gc.md) 持久格式/GC 兼容不同：讨论同一兼容运行时恢复时，历史结果是否仍匹配正确的逻辑调用。
- 一手来源：Temporal OpenAI Agents TypeScript integration [README：Upgrading open runs](https://github.com/temporalio/ai-integrations/blob/f3f9f31bb19dc22484b2fc63aed2b27cde63af83/typescript/openai-agents/README.md#upgrading-open-runs)，固定 commit `f3f9f31bb19dc22484b2fc63aed2b27cde63af83`，README blob `c6c466e5a76e63eaa47909818b0c09d929ac36cd`。同一 SHA [package.json](https://github.com/temporalio/ai-integrations/blob/f3f9f31bb19dc22484b2fc63aed2b27cde63af83/typescript/openai-agents/package.json) 中 package version 为 0.0.0（源码发布占位），Temporal TS 依赖范围 ^1.24.0、Agents Core/OpenAI peer ~0.22.0；这些是声明范围，不是 npm 实际已发布包或部署锁定版本。本次未运行 Temporal、未证明某 npm 发布包含这些变化。
- 项目公开基线 [M20 fd0de19ab37cffa5be697be19ecceed2730aa895](https://github.com/bzhang870520/agent-poc/tree/fd0de19ab37cffa5be697be19ecceed2730aa895)、[PR #21](https://github.com/bzhang870520/agent-poc/pull/21) draft，CI [52504965208](https://github.com/bzhang870520/agent-poc/actions/runs/52504965208) success（2026-12-31复核）。本地更新里程碑代码不可公开审查，不推断其已解决本问题。

## 一、原文事实（源说明，不是本次实测）
Temporal 的该 TS 集成将模型调用作为 Activity 调度、记录输出供 Workflow replay 使用。其升级指南明确指出：相同类型模型 Activity 的输入不会由 replay 比较。如果两个并行分支改变调度顺序，类型序列仍相同，历史中的两个结果可能交换归属，而 replay 可以不报错。若命令类型、取消路径等实际改变，也可能直接出现 nondeterminism。维护者建议受影响的开放运行先完成或固定旧 Worker 版本；先更新模型 Activity Worker，再升级 Workflow Worker，避免旧 Worker 丢掉新配置 marker。
另一个不同的兼容点：该 README 描述 TS runner 新行为沿上游实现/测试，Agent 自身指定的 model 优先，runConfig.model 只为未指定的 Agent 提供模型；Python 插件沿 Python SDK，run model 优先。老 TS run 继续时，下一次真正新发出的模型调用可能采用不同配置。文档、默认配置、历史结果和实际发送请求是四种证据，不可把其中之一冒充运行模型 ID。此行为是该集成固定源码的说明，并不适用于所有 Temporal SDK、AgentScope 或 DSH。

## 二、对当前 Java 控制面的启示（推断）
[M20 WorkerGateway.compatible](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/main/java/io/agentpoc/worker/WorkerGateway.java#L336-L341) 已对 runtime kind/version、checkpoint format、Task/Session/Workspace、Workspace revision、immutable input digest 做兼容守卫。这是基础，不建议移除以求跨版本 resume。[M12 原生恢复验收在 M20 的代码](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/src/agentscope-test/java/io/agentpoc/AgentScopeHarnessIntegrationTest.java#L112-L176) 已明确两 JVM/CP 重启、历史 marker 与结果相同、恢复阶段 1 次模型/0 次工具、一个 Inbox、旧 lease 失效；但该测试并不是两个同类型并行模型操作在不同调度顺序下的语义绑定测试，也未证明真实 provider 模型配置升级兼容。不能由外部参考断言当前 PoC 有串结果缺陷。
- 版本兼容应至少覆盖持久表示、执行命令、逻辑操作-输入-输出绑定、有效配置；只有可安全验证的原生兼容才能 resume。业务步骤或模型操作要有稳定逻辑身份（Task/step/turn/logical op 与同轮调用顺序/调用角色的确定性标识）、输入引用+版本/摘要、结果引用与采纳版本；attempt/lease epoch 是重试与执行代次，不能当逻辑操作本身；历史结果不可随着调度顺序自动重新匹配。
- 对新调用区分经授权配置、runner 解析结果和 provider 实际可观测 model ID/version。如果 provider 不暴露则记 unknown；改模型/工具策略时显式版本或停在安全边界等待授权，不能默默续接旧批准。模型/工具/数据许可仍由执行点复核，历史 receipt 不授予当下权力。禁止从旧 checkpoint 恢复绕过撤权和模型外发范围。
- 不要求把原生 Harness 的内部历史全部抽象为通用 Temporal Workflow；先保留现有 opaque checkpoint、安全 rebuild 的限定条件与旧版运行器。记录范围限必要 metadata/绑定摘要，防止 prompt 或凭据进入 Trace；敏感输入摘要亦应按租户限制访问。兼容验证、新旧部署并存与延长保存版本有成本，先对确有运行中升级需求的 Harness 小规模试验。对于不支持验证逻辑操作绑定的运行时，宁可固定旧版本或显式阻断，而不是把不兼容复位成新外部动作。

## 三、最小实验（待 Codex 验证；本次未执行，不需要付费模型）
1. 固定两并行的只读模拟模型操作 A/B，fake model 按固定输入分别返回唯一 token A/B，保存两份独立记录以及逻辑操作、输入指纹、模型配置与结果引用。在历史边界停 Worker，固定旧版恢复作对照，检查 A→原A、B→原B、每个历史操作实际调用次数和最终根结果。不能仅断言 Session ID 没变或 replay 未报错。
2. 新版改变并行分支调度顺序，但操作类型相同；另设不同命令类型作负例。正确行为为按逻辑标识复用正确结果，或兼容守卫拒绝/固定旧版；绝不能 A/B 对调后仍通过。历史不可改写。记录 mismatch、旧版 pin 与拒绝原因，旧 lease 不得提交新证据。
3. 用相同预录历史、Agent model X 与 run model Y；fake provider 捕获下一次真正新调用的 resolved model/config。对照 precedence 变更、显式版本化的新未来行为、缺失 runtime metadata；不将记录中的历史模型或配置默认值当实际新调用，未经授权变更 fail closed。对不同 Activity/Workflow Worker 版本混跑单独测试。
4. 可控失败点：重启前未记录模型响应者标未知，与已记录结果重放区分；若含工具写入，继续使用 Q001 的远端对账分支，不盲目 replay。检查恢复读取权限、旧证据引用并发、版本漂移与操作绑定；使用无敏感合成数据，外部调用和真实业务写入为 0。

建议先将第 1/2/3 项加入未来 Harness 升级兼容验收清单，量化安全拒绝率、错误绑定数（必须 0）、额外历史存储和滚动升级成本；仅在实际需求及证明充分时扩展 native resume。无需现在改变架构或引入 Temporal。
