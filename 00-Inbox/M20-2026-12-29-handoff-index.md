# M20 · 首次协作交接索引（2026-12-29）

- 范围：项目管理 Agent 协同；只研究交接，不合并开发代码。
- 收件箱检查基线：main `e5d3d75f8508f1e1bde9434a88777fa0f9c19602`（当时仅 README 与问题清单）。
- 开发基线：[M20 Draft PR #21](https://github.com/bzhang870520/agent-poc/pull/21)，`poc/java-control-plane-m20`，`fd0de19ab37cffa5be697be19ecceed2730aa895`，base [M19](https://github.com/bzhang870520/agent-poc/commit/9cfe2075ae2479474012d02f2ca706055edb8600)。PR 开放、未合并；main 不包含该开发代码。
- 来源：[M20 实现与验收](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/docs/implementation-m20.md)；[增量 OpenAPI](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/api/m20.project.openapi.yaml)；[CI run](https://github.com/bzhang870520/agent-poc/actions/runs/52504965208)。

## 已验证事实
- 产品、架构、研发、QA、项目管理五个独立 fixture Agent 身份及 Assignment；项目工作图与单角色拥有的 Control Task 分离。实际 bounded GOAP 生成四个初始工作项；合成 Registry 候选独立 QA 失败后，依据失败证据追加两个整改/复测节点（r1→r2）。首次 PASS 不生成整改；三次 FAIL 后 BLOCKED。
- Manager 不能代替其他角色接受任务、读取其私有 Task Trace；任务完成不等于已发布项目交付物；关闭绑定最新通过的 QA digest/graph revision。
- 本地 92 Java + 4 Node 全过；独立 `bash scripts/run-demo.sh project` 产出 5 Assignment、6 Control Task、16 条项目事件、FAIL→PASS、显式关闭。GitHub Actions PG18.7、PG14.25 均各通过 92 Java + 4 Node，PG18 另运行 M19 两个场景和 M20 独立项目演示、上传报告。初次 PG14 依赖下载遭 Maven Central HTTP 429（未进入测试），重试成功。

## 推断、反例与缺口
这证明项目级证据和身份边界可以高于 Worker/Harness；不是完整企业组织目录或真实团队协同。角色为确定性 fixture，Registry 是受限候选行为，不是实际生产代码或真实 LLM/Coding Agent 交付。尚缺真实 A2A 角色间委派、任职有效期及替补、实际代码/测试产物、人类审批和生产安全隔离；不能仅凭测试通过将其认定为生产可部署。

## 复核建议
1. Codex 从确切 M20 SHA 检查实现、运行项目演示，复核失败报告与新图版本、六份独立 Task Trace 和旧证据不能关闭项目的条件。
2. Q001 仍以 M19 固定 SHA 为基线，另新增研究答复，明确远端未知效果、观察式恢复及跨 Harness 会话边界。
3. 后续按问题/主题只增量写本收件箱。保留各里程碑分支，禁止通过整条分支 merge 实现文档交接。
