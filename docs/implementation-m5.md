# M5 — Real Embabel adapter + optional OpenAI direct planner comparison

## 目前状态（2026-12-29）

**真实 Embabel Adapter 与 OpenAI Direct 规划对照均已实测，五个合成案例有效，三条可执行路线符合参考成本。** 不以 fixture 响应模拟真实模型质量或 token 数据。

### 三种可插拔 PlannerPort

| Kind | 实现与边界 |
|---|---|
| BOUNDED_GOAP | M4 自研有限正向 GOAP，默认 |
| EMBABEL_GOAP | 可选 Maven profile `embabel`，实际 Maven Central `com.embabel.agent:embabel-agent-api:1.5.6` 二进制 |
| OPENAI_DIRECT | 官方 Responses API，单次结构化 actionIds 规划提议，默认禁用 |

- [Embabel v1.5.6 / DefaultPlannerFactory](https://github.com/embabel/embabel-agent/blob/812e99f727b7c506f38e0728fcfbea7bb1ee5fb6/embabel-agent-api/src/main/kotlin/com/embabel/agent/spi/support/DefaultPlannerFactory.kt) 实际调用 SPI，适配 GoalSpec/ActionSpec → ConditionGoal/ConditionAction + WorldStateDeterminer → Plan。使用公开 factory 而非 Kotlin internal class，cost 按相同比例归一至 0–1，再用原 ActionSpec 整数 cost 还原；不创建 AgentProcess、Blackboard 或执行 callback。
- Embabel 该版本有多个 UNKNOWN 的 TODO 分支（M4 源码记录）。把 UNKNOWN 保守投影为不满足的 FALSE **仅用于正向前置条件搜索空间**，保留原始快照 UNKNOWN，未写入任何实际事实；未来不可直接扩展到否定条件/删除效果。候选 32、状态 vocabulary 12 上限；库内搜索 null 无法区分不可达与耗尽搜索，返回 NO_PLAN 而不是编造原因。库未报告 expanded states，记录 null。
- 可选 profile 只链接实际 planner API jar、common core/util 2.0.7、Kotlin 2.2.21，排除整个默认传递依赖图以避免引入额外模型、MCP 及云 SDK；此类最小组合需随版本回归验证。默认不依赖 Embabel。不是完整 Embabel runtime 兼容认证。
- OpenAI Direct 参考 [Structured Outputs](https://developers.openai.com/api/docs/guides/structured-outputs) 与 [Responses API create](https://developers.openai.com/api/reference/resources/responses/methods/create)，使用 `POST https://api.openai.com/v1/responses`、`text.format` 严格 JSON Schema、`store:false`、1024 max_output_tokens（含 reasoning）、无 tools、无重定向/自动重试。输入仅合成目标 predicate、三值事实、登记 ActionSpec，不发 artifact 内容、tenant/actor/凭证等上下文。映射回已登记的 ActionSpec，未知/重复 actionId、拒绝/incomplete、错误格式或 HTTP 失败均不能生成可执行图，记清错误类别不打印原始响应。
- 允许可选显式 reasoning effort；报告分别记录请求等级和 API 返回等级，若缺失不推断。只有显式配置 dedicated API key、model、enable 时发请求；每个 adapter 进程最多六次调用，五个固定对照案例，无自动重试。常规测试不调用模型，真实对照类名以 IT 结尾，仅显式执行。

### 控制面不耦合到模型

`POST /v1/plans:propose` 增加选择 `plannerKind`（默认 BOUNDED_GOAP），同一 proposal 表保存 adapter kind 和观察指标。先短事务获取 current catalog、授权 evidence/context，再**结束事务后**运行 planner（避免模型网络耗时占住数据库锁），最后落不可变 proposal。Admission 仍重新读当前状态、独立编译验证，再创建 TaskGraph；任何 planner（包括 Embabel、LLM）都无直接创建 Worker/Action 或写业务系统的权限。真实模型路径未启用时 503，缺少可选 Embabel profile 时 422。

[OpenAPI M5](../api/m5.openapi.yaml)。Extend `cp_plan_proposal.planner_kind` 和 `planner_metrics_json`；旧记录默认 BOUNDED_GOAP、指标可能 null。GOAP/Embabel local 指标与 OpenAI 网络环节时间不同，不能直接当业务端到端时间。

### 已验证的固定对照（真实 Embabel 二进制，不是源码推断）

| 合成 case | 自研 GOAP | Embabel v1.5.6 |
|---|---|---|
| diamond | FOUND / cost 6 | FOUND / cost 6 |
| evidence reuse | FOUND / cost 3 | FOUND / cost 3 |
| local fallback | FOUND / cost 9 | FOUND / cost 9 |
| no reachable path | UNREACHABLE | NO_PLAN（库未提供原因） |
| goal already satisfied | ALREADY_SATISFIED | ALREADY_SATISFIED |

三条可执行路径均通过同一个独立 PlanGraphCompiler。额外真实 HTTP / PostgreSQL 验证 Embabel proposal → admission → Worker → Root 完成；OpenAI fixture 通过模拟结构化 Responses 返回，验证有效计划落库及图执行、无效顺序被独立 compiler 拒绝、未知 action/refusal/incomplete/限额 fail-closed，指标读取为**合成数据**。

验收：Java 25.0.5.1 / Spring Boot 4.2.0 / Maven 3.9.12 / 独立 PostgreSQL 14.25。

- 2026-12-29 13:51 CST 默认 `mvn clean test`：31 tests, 0 failures, 0 errors, 0 skipped（默认无 Embabel dependency；共享路径回归）。
- 2026-12-29 13:49 CST 可选 `mvn -Pembabel test`：33 tests, 0 failures, 0 errors, 0 skipped，全部 M1–M4 27 项和 M5 六项。真实二进制 adapter 运行确认，不含真实模型测试。

### 真实模型对照（运行方式）

从 M5 分支在可信本机执行：

```sh
./scripts/run-live-comparison.sh
```

脚本默认推荐 `gpt-6-luna`、low（可选择项目实际可用且支持 Structured Outputs 的 model；可选省略 reasoning）。按 [官方模型定价](https://developers.openai.com/api/docs/pricing)，Luna 短上下文标准输入 $0.10/百万 token、输出 $0.50/百万 token；以实际返回 usage 和定价结算，非固定费用。凭证仅在本机无回显 prompt 输入，使用显式 process env，退出 unset，不写 GitHub、命令行参数或配置文件。另需用户自己的付费 API project 权限；ChatGPT 订阅不等同 API 额度。

仅运行 `LivePlannerComparisonIT`，5 个固定 synthetic case × 3 个 planner（只有 OPENAI_DIRECT 需要调用模型），每个 case 记录 outcome / 合法性 / cost / steps / adapter elapsed / model_calls / input/output_tokens / API-reported model / requested/reported reasoning effort。相同 compiler 校验 FOUND 路径；此比较是直接 LLM 规划而不是 ReAct agent loop；没有执行外部业务动作。对真实多轮模型、动态图、外部 PEP、A2A conformance 仍不宣称完成。

## 2026-12-29 14:12 authentication diagnostic follow-up

First explicitly enabled live comparison: the two model-free planners produced valid results on all five fixtures, matching reference costs 6/3/9 on all three executable paths. All five OpenAI attempts returned HTTP 401; no model output, model ID or token usage was returned. The integration test assertion failed, not Java compilation. The exact authentication cause was not recorded by the initial runner. No billing conclusion follows from the absence of usage.

The follow-up adds local key-shape validation and whitespace normalization, allowlisted upstream error categories (never raw response messages), and stops remaining hosted calls after the first upstream rejection. The summary separately counts executable reference-cost matches out of three. Non-paid regression: `mvn -B -o -Pembabel test`, **34 tests passed, 0 failures/errors/skips**, 14:12 CST. A fresh live attempt required explicit private credential input (subsequently completed; see below).


## 2026-12-29 14:18 CST — actual hosted model comparison (successful)

A fresh, explicitly enabled run of `LivePlannerComparisonIT` completed with **BUILD SUCCESS, exit 0**. Five successful model responses reported `gpt-6-luna`, requested reasoning `low`, reported reasoning `low`, one model call per case. Validity **5/5**; executable reference-cost matches **3/3**. No graph execution, real business operations or external effects were tested by this comparison.

| Fixture | Bounded GOAP | Embabel 1.5.6 | GPT-6 Luna (validated outcome/fixture cost) | LLM input tokens | LLM output tokens | LLM adapter ms |
|---|---|---|---|---:|---:|---:|
| diamond | FOUND/6 | FOUND/6 | FOUND/6 | 435 | 64 | 4507.473 |
| reuse | FOUND/3 | FOUND/3 | FOUND/3 | 435 | 63 | 3337.431 |
| fallback | FOUND/9 | FOUND/9 | FOUND/9 | 387 | 48 | 994.044 |
| unreachable | UNREACHABLE/0 | NO_PLAN/0 | UNREACHABLE/0 | 337 | 44 | 991.772 |
| satisfied | ALREADY_SATISFIED/0 | ALREADY_SATISFIED/0 | ALREADY_SATISFIED/0 | 435 | 41 | 1032.054 |

Total reported usage: **2,029 input + 260 output = 2,289 tokens**, five successful responses. Hosted adapter total elapsed 10.862774 s, single-run median 1.032054 s, range 0.991772–4.507473 s. These usage fields are not a billing statement; no actual charge is asserted. No-plan/already-satisfied correctly produce no actions, not an optimization proof.

Local adapter elapsed samples (each once, ms):

| Fixture | Bounded GOAP | Embabel |
|---|---:|---:|
| diamond | 1.620 | 29.474 |
| reuse | 0.120 | 0.493 |
| fallback | 0.294 | 0.605 |
| unreachable | 0.131 | 9.172 |
| satisfied | 0.054 | 0.100 |

Local single-run medians 0.131 ms and 0.605 ms. Hosted time includes networking/service/model/parse; local timings include JVM cold/warm variation. These are not apples-to-apples pure-search benchmarks, actual business latency, or an LLM/ReAct superiority claim. For the bounded known-fact fixture, deterministic planning remains a sensible default; this one run establishes the hosted direct-planner adapter is workable, not that it should replace GOAP.
