# M20：企业 Agent 平台研发项目的组织协同

## 决策

从通用控制面转入第一个项目管理场景：**研发 Capability Registry 的能力禁用治理**。
目标：启用的版本可以取得新 resolution；禁用后必须阻止新 resolution；此前的版本证据可读。
这是一个足以验证跨职能协同、反馈重规划、独立验收以及最终责任人的小闭环。
不是在 M20 直接发布生产 Registry 功能，也不是企业项目管理全量产品。

## 分层

```mermaid
flowchart TD
  M["项目管理 Agent / Goal + Assignment"] --> P["GOAP Planner / Proposal"]
  P --> C["项目 Graph Compiler / 工作项依赖"]
  C --> PR["Product：PRD"]
  PR --> AD["Architect：ADR"]
  AD --> DE["Developer：候选实现 r1"]
  DE --> TE["QA：执行合成 Registry 验收"]
  TE -->|"FAIL，精确证据"| RP["GOAP 修订 r2，旧证据保留"]
  RP --> FIX["Developer：整改 r2"]
  FIX --> RT["QA：独立复测 r2"]
  TE -->|"PASS"| REVIEW["Ready for review"]
  RT -->|"PASS"| REVIEW
  REVIEW --> CLOSE["Project Manager：基于最新 QA digest 显式关闭"]
```

### 组织模型

项目是领域 aggregate；`ProjectAssignment` 区分角色（职责）和独立 Agent Principal（身份）。
项目负责人 Agent、Product、Architect、Developer、QA 共五个角色。当前为固定 fixture 配置，
使用五个不同认证 Token；每个项目持久化五个稳定 Assignment ID。角色与 Worker Host
不是同一概念。角色通过已认证、同项目、同 Assignment 的自身身份 accept 工作项，
不能由项目管理 Agent 伪装成另一角色接纳；任意外部 Agent 不可访问项目。若某个角色身份未配置，
新项目直接拒绝（422），不创建永远无法处理的任务。

### 领域图与控制面边界

- 领域 `cp_project_work_item` / `cp_project_edge` 是项目目标和交付物之间的依赖图，
  不把领域状态伪装成 M2/M6 的单 owner Control TaskGraph，也不复制 Control Task 执行状态。
  新的项目 API 在 [M20 contract](../api/m20.project.openapi.yaml)，M17 既有接口不改。
- 实际调用已有 **BOUNDED_GOAP**。初版 goal 是取得 QA 证据（不能把规划的预计效果说成已有 PASS），
  对明确的角色任务 catalog 求解；独立编译器校验 action allowlist/version/签名、正向前置条件、
  证据生产者与目标覆盖，再从实际前置条件生成边。GOAP 只提出项目工作项，不能授权执行。
- QA 真正发布 FAIL 后，基于该报告的 digest 重新求解，追加两个新工作项（整改和复测）；
  旧 PRD、ADR、候选实现和失败报告保持不可变，后续不得用旧证据关闭新图。
  首轮就 PASS 时只有原四个工作项，无预先安排的整改；最多三个图版本，三次 FAIL 后 BLOCKED，
  不无限规划。当前 bounded catalog 不是通用项目规划/任意图编译器。
- 角色 accept 时提交严格限定的 draft variant。项目层计算规范 JSON 与 SHA-256，
  依赖的已发布证据 digest 包含在 draft；以 digest seed 通过保留 `internal:project:` key
  **创建该角色真正拥有的 M1 Control Task**，同 variant 重放返回原 Task。
  外部 /v1/tasks 不得抢占内部 submission key。目的不是重新实现 Task 调度或凭证。
- 执行层使用现有 managed Worker Gateway 的真实 DIRECT adapter 验证 seed 引用，
  Worker 产出原始 M1 Task artifact。必须由同一个角色以 exact draft digest 发布领域交付物：
  验证 Task COMPLETED、Task owner、输入引用、实际 artifact 及其内容、draft digest。
  **M1 validation 只是引用与执行凭证，不宣称真实业务文档/代码已由 LLM 审查。**
  Task 完成和项目 deliverable publish 是不同状态；有 Task 但未发布上游证据时，后续节点仍 WAITING。
- 项目成员可读项目共享的已发布 typed deliverable 及关联 Task ID；他人未发布 draft 隐藏。
  项目负责人可见项目进度和发布证据，但无法借此查看另一角色私有 Task Trace。
  GET Project 在 PostgreSQL repeatable-read 一致性视图内查询；写入依赖/图修订/事件/关闭在项目行锁下串行。
- Project closure receipt 绑定 manager、当前 graphRevision、最新 PASS test digest 和 operation key。
  不是外部业务效果的审批收据，不是根 Control Task Inbox（六个独立角色 Task 各保留原有 Inbox）。
  精确 replay 不重新关闭。

## 角色交付物契约和独立验证

| 角色 | 交付物类型 | 合成内容 |
|---|---|---|
| Product | REQUIREMENTS / PRD | 3 条验收标准 |
| Architect | DESIGN / ADR | 版本保留、禁用检查与 resolution 边界 |
| Developer | IMPLEMENTATION | 候选 Registry 模式 IGNORE_DISABLED 或 ENFORCE_ENABLED |
| QA | TEST | 引用精确 candidate digest，实际执行三个检查，系统计算 outcome |
| Manager | PROJECT_CLOSURE | 精确最新通过报告与图版本绑定的关闭收据 |

QA 不提交一个任意 PASS 字符串。项目测试适配器实例化受限 RegistryCandidate，
真实执行 resolve(enabled)、disable 后 resolve、历史版本读取。
第一候选 IGNORE_DISABLED 在第二个检查失败，整改候选 ENFORCE_ENABLED 全通过。
这是一项可执行的合成候选行为，不是任意源代码/真实仓库构建，QA 角色提交
VERIFY_CANDIDATE 触发独立验证，不能由开发者修改报告、篡改已接纳 draft 或代替 QA 发布。
产品与架构角色交付的是合成结构化规则，不接真实公司项目，也无付费模型调用。

## API 和运行

- POST /v1/projects：Manager 创建，返回实际 GOAP revision、role assignments 及工作图。
- GET /v1/projects/{id}：项目成员共享的审计/状态视图。
- POST /v1/projects/{id}/work-items/{node}:accept：分配角色接受并创建其 Task。
- POST /v1/projects/{id}/work-items/{node}:publish：绑定已完成的独立 Control Task 后发布。
- POST /v1/projects/{id}:close：Manager 确认最新通过证据。
- 实际执行沿用原 /v1/worker-gateway；project role 私有 Trace 沿用 /v1/tasks/{id}/trace。

```bash
bash scripts/run-demo.sh project
# 已缓存依赖
bash scripts/run-demo.sh project --offline
```

独立 Java main 使用随机 fixture 角色凭据和全新 PostgreSQL 18.7 临时实例，
绑定 loopback；没有直接 SQL 查询或修改业务事实，不需要 LLM API Key。
终端输出 M20 PROJECT DEMO OK，5 roles / 6 Tasks / r1→r2 / FAIL→PASS / closure；
打开 `target/m20-project-demo/project-*/review.html`，查看真实工作图、角色、证据和关闭凭证。
同目录 `project.json` 为实际项目查询，`role-traces.json` 分别由对应角色授权获取六个 Trace。
合成报告不含 Token；它是离线审阅报告，不是长期运行的生产管理台。

## 验收和留项

新增四组真实 HTTP/PostgreSQL 集成验证：
1. 五角色授权、错误角色/未认证/外部成员隔离；项目负责人无法代替角色接受，
   预留 key 禁止外部提交；并发 accept 无重复 Task，draft 私有且不可替换，
   Task 完成前/交付发布前的依赖均拒绝。真实失败报告触发 r2（GOAP 两步），
   CP restart 后完成整改和复测，旧 QA digest 或旧 revision 无权关闭，exact close replay。
2. 初次候选通过只产生四个工作项，无整改图。
3. 三次失败达到 bounded BLOCKED，不能谎称关闭。
4. 不完整角色配置拒绝项目。

**实际本地结果（2026-12-29）**：Linux amd64、JDK 25.0.5.1、Maven 3.9.12、
Node 24.24.0、PostgreSQL 18.7，全量 92 组 Java + 4 组 Node 通过（0 失败/错误/跳过）。
独立 project 演示通过：五个 Assignment、六个独立 Control Task、六份对应角色 Trace、
两次真实 GOAP 提案分别四步与两步、16 条项目事件、FAIL→PASS、精确 Closure。
HTML/JSON 的 Task、角色、图 revision 与 closure digest 逐项核验；实际保留 M19 两个演示
均重新运行通过。OpenAPI 扩展 5 paths / 15 schemas，引用校验通过。
Hosted CI 结果另见 PR checks。

现有 M19 的 A2A/Harness/Planner 演示和 M18 双数据库回归仍保留。CI PG18 另运行
M20 独立场景，上传离线报告；旧版仅回归。下一步可以实现**项目 Role Agent 的真实 A2A
协同/任务委派与实际 Coding Worker 的代码产物验收**，将固定合成角色客户端替换成真实执行者。
此外，生产组织目录、任职有效期、代理权限、项目级身份/人员变更、真实审批和安全边界均待建设。
