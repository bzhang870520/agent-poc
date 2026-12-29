# M19：独立可运行的端到端演示

## 1. 如何运行

从 M19 分支的干净 checkout 开始；需要 JDK 25、Maven、Node（见 `dsh-worker/package.json`）、npm、非 root 用户。
与 M18 一样默认使用固定嵌入式 PostgreSQL 18.7，**不连接现有环境**。

```bash
bash scripts/run-demo.sh both     # 两条链路，分别创建独立数据库
bash scripts/run-demo.sh a2a      # A2A 入站固定 diamond；注入一次 GET 503
bash scripts/run-demo.sh plan     # Embabel GOAP 真实提案→编译→执行
bash scripts/run-demo.sh both --offline # 依赖已缓存后不下载
```

首次需下载 Maven/Node 依赖，无 API Key。脚本安装固定 npm lockfile（禁止 install
scripts）、编译 opt-in Maven demo source，使用独立 JVM 启动
`io.agentpoc.demo.DemoMain`（不是 JUnit、不是已有测试方法的包装）。
依赖可通过与 M18 相同的 `MAVEN_REPO_LOCAL` / `MAVEN_SETTINGS` 管理。
每次运行生成独立随机身份和临时数据库，CP 与 Peer 仅绑定 127.0.0.1 随机 port；
完成或异常时关闭应用、Peer、数据库，原有数据库与 Git 工作区数据不变。
启动器没有执行数据库 SQL 查询或写入语句；所有业务操作、状态查询和故障释放使用已存在的 HTTP 接口。
实际嵌入式 PostgreSQL 测试进程由 Zonky 启停。无需手工查库、复制 ID 或更换 Token。

每条成功链路终端出现 `M19 DEMO OK`；打开紧随其后的 `M19 OUTPUT` 路径：
- `review.html`：从这次实际收据和 Trace 生成的可离线查看报告，包含真实节点、依赖、运行时、恢复和交付 ID。
- `receipt.json`：关键执行事实，包含 Harness 的 2 次脚本模型轮次 / 1 次真实工具调用证据、远端 POST/GET 计数、ACK。
- `trace.json`：终态且已 ACK 的 M17 owner-scoped Trace 视图。
- `target/m19-demo/<scenario>-<random>/` 每次新建，避免覆盖前一次演示证据；
  重跑产生一个新的 root（不同隔离数据库），同一轮相同 message/plan/complete/ACK 则必须幂等。

本轮未创建生产服务、修改 v1 API 或依赖 LLM。静态 HTML 不含外部脚本，无需提供真实身份、文件或业务数据。
M18 `verify-poc.sh` 的 clean 会删除本地 target 下旧构建及演示报告；若需长期保留请复制报告目录。

## 2. 两条链路及区别

```mermaid
flowchart TD
    A["A2A SendMessage（固定注册图）"] --> G["TaskGraph / Control Plane"]
    P["Embabel GOAP（提案）"] --> C["独立 Graph Compiler / Admission"]
    C --> G
    G --> AS["Prepare / AgentScope 2.0.5"]
    AS --> RA["Analyze / A2A HTTP Peer"]
    AS --> RV["Validate / A2A HTTP Peer"]
    RA --> DSH["Combine / DSH 0.4.0-rc.1"]
    RV --> DSH
    DSH --> T["Root Task / Artifact"]
    T --> I["Inbox / 显式 ACK"]
    I --> trace["Owner-scoped Task Trace / Receipt / HTML"]
```

注意：两种入口是**两个独立的演示 root**，不是假装当前 A2A 固定图
已动态调用 Embabel。A2A 标准消息协议不暴露内部 Control Task ID。

| 入口 | admission | Prepare / Join | 远程节点 | 故障及交付 |
|---|---|---|---|---|
| a2a | A2A HTTP+JSON SendMessage，固定注册 diamond | 分别真实 AgentScope / DSH | 两个 loopback A2A Peer | 一次 HTTP GET 503；释放/重领；A2A Inbox 显式 ACK |
| plan | HTTP Embabel GOAP 提案，独立 graph 编译与接纳 | 分别真实 AgentScope / DSH | 两个 loopback A2A Peer | 正常路径，Control Plane Inbox 显式 ACK |

两个运行时继续采用已经验证的固定工具、脚本 Model、限定的合成输入；
不是伪造 Provider 调用、不是拿生产 LLM 的输出，也不是两个完整的生产 Agent 进程。
AgentScope 执行实际 HarnessAgent；DSH 启动实际 Node 子进程，运行固定版本的 AgentLoop。
两个远端 Peer 确实经过 HTTP、读取实际 Prepare 产物并返回合成分析/校验结果；分别验证
Card、Message Send、Task Get、持久 journal 及结果校验。Peer 是本地测试替身，
未连接企业真实组织或第三方 Agent。

## 3. 演示与已有验收的关联

- 每条运行 5 个 Control Task（含 root）、4 个 Session、1 个逻辑 Workspace；
  实际 Prepare 和 Join 的 Session 不同，Workspace ID 一致。
- plan：使用 Embabel GOAP 的实际提案及其 ID；重复 admit 只返回同一 root；
  Trace 中 graph revision 的 planner_kind 与 plan_id 一致。入站 A2A 映射为空，不能伪造协议 ID。
- a2a：发送一次入站 message，重复发送保持相同 Task/Context ID；一个 outbound Peer
  返回已知 Task，再真实 GET 503。调用 Worker Gateway release 使旧 lease 过期（没有直接改库），
  同一注册显式 reclaim，epoch 1→2，旧 attempt 拒绝， recoveryMode=REMOTE_OBSERVE_ONLY，
  原 Task/Session/Workspace 不变；只 GET 恢复，不再次 POST。此处是协作式 Release/重领，
  **不是物理 Worker 宕机、进程杀死或跨机器注册恢复**，M18 的跨 CP context 恢复另有回归验证。
- a2a 在完成后通过同一身份的两个现有 Inbox 以精确 deliveryId 做关联：
  A2A Task ID → Agent Message Inbox → Control Plane Inbox → Control Task ID → Trace。
  不添加非标准 A2A 字段，也不使用 SQL 查映射。此桥仅在交付产生后可用。
- Join 之前无 root Inbox；之后恰一条；真实 Join 输出与根产物和 A2A GetTask 结果一致。
  完成、入站 message/Plan admission、ACK 重放不增加根 Task 或交付；后续 worker claim 无活可领。
  其他 Agent 查询 Trace 为 404；实际 root Trace 与交付已 ACK 相符。
- a2a 共有 5 个 attempt（一次恢复），远端各 Send=1，Get 分别 2/1；
  plan 共有 4 个 attempt，远端各 Send=1 / Get=1。
  两条路径都执行实际 AgentScope 和 DSH，非只出现绑定声明。

## 4. 实际执行验收（2026-12-29）

Linux amd64 / JDK 25 / Maven 3.9.12 / Node 24.24.0 / PostgreSQL 18.7。

| 入口 | Task / Attempt / Session / Workspace | outbound Send / Get | ACK | 结果 |
|---|---|---|---|---|
| a2a | 5 / 5 / 4 / 1 | 2 / 3 | true | 通过，旧 Lease 拒绝，观察式恢复 |
| plan | 5 / 4 / 4 / 1 | 2 / 2 | true | 通过，Embabel 提案与 Trace plan ID 一致 |
| a2a 独立重复运行 | 5 / 5 / 4 / 1 | 2 / 3 | true | 新 root 与新 delivery，独立通过 |

两种入口的最终 review.html、receipt.json 和 trace.json 已逐项核对 ID、真实运行时标签、
ACK 和 planner/recovery 证据一致；HTML 不含脚本或外部资源。
M18 保留的完整 PG18 本地回归：88 Java + 4 Node 全过（无失败、错误、跳过）。
最终演示使用 `--offline` 实际运行 both 并再次独立运行 a2a。
Hosted CI 实际运行结果另见 PR checks。

## 5. CI 与工程边界

在原 M18 两版本回归之上，pg18 job 另运行 `scripts/run-demo.sh both`，上传实际
`review.html`/`receipt.json`/`trace.json`，通过 PR 的 GitHub Actions artifacts 下载。
pg14-legacy 保留兼容性回归但不用于默认 demo。CI 不连接 provider，不使用账号密钥，
不自动部署、不自动合并。M19 未增加生产领域能力；也未声称通过真实部署、安全隔离或业务系统测试。

下一阶段再决定第一个业务闭环；可用这个已运行的控制面演示给业务/研发共同看，
确认业务动作、权限与验收责任边界。
