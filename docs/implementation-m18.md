# M18：控制面全链路集成验收与工程化加固

## 1. 本轮不新增业务 API

M17 已形成 Task/Graph 的一致性审计面；M18 不增加 Planner、Harness 或业务领域模块，
而是验证不同组件组合后的持久化行为。当前 API 仍以 [M17 OpenAPI](../api/m17.openapi.yaml)
为准。

本轮交付：（1）默认维护中 PostgreSQL 版本；（2）同一真实 HTTP 任务贯穿三次
Control Plane 启动与失效 Worker 恢复；（3）统一的本地回归命令与 GitHub Actions CI。

## 2. 数据库基线

Zonky Embedded PostgreSQL 2.2.3 的默认二进制为 14.25。PostgreSQL 社区已停止维护 14
（见 [官方 18.7/14.25 发布说明](https://www.postgresql.org/about/news/postgresql-187-1712-1616-1520-1425-and-19-rc-2-released-3442/)；
[维护周期](https://www.postgresql.org/support/versioning/)）。通过该库
[官方 BOM 配置方式](https://github.com/zonkyio/embedded-postgres#postgresql-version)
将 Maven **测试**默认二进制固定为 18.7.0；不是改生产数据库或生产 JDBC 配置。
保留显式 `pg14-legacy` profile，仅验证此前 PoC 基线，不建议新部署使用 14。

新集成用例在实际应用 DataSource 上执行 `SHOW server_version_num`，断言 PG18 为
180007、PG14 为 140025；避免只检查 pom 版本却实际启动其他二进制。两个版本各自
使用全新隔离数据库；同一版本内部执行多次应用重启。没有做现有 PG14 数据目录的大版本迁移，
也没有证明 PG18 集群 HA、备份、升级或生产负载能力。

## 3. 完整故障路径

```mermaid
sequenceDiagram
  participant A as Employee/Caller Agent
  participant C as Java CP + persistent PostgreSQL
  participant W as Managed local Worker
  participant R as Managed remote Worker
  participant P as Loopback A2A peer
  A->>C: SendMessage and A2A Task ID
  C->>W: Prepare
  W->>C: Durable completion
  C->>R: Claim remote node epoch 1
  R->>P: POST message (one send)
  P-->>R: Known remote Task ID
  R->>P: GET status
  P-->>R: 503 (failure injection)
  Note over C,R: Registration expired; lifecycle finding persisted
  Note over C: Stop first CP context; restart on same DB
  A->>C: Replay same message / same A2A Task
  C->>R: New registration; reclaim epoch 2
  R->>P: GET only
  P-->>R: Completed result
  R->>C: Commit remote receipt, execute sibling
  C->>W: Join
  W->>C: Root completed, one durable Inbox
  Note over C: Stop second CP context; restart on same DB
  A->>C: GetTask / trace / explicit ACK
  C-->>A: Same result and delivery; logical ACK once
```

`PersistedReplayRestartTest.integratedManagedA2aGraphRecoversKnownRemoteAcrossRestartsAndDeliversOnce`：
- 两个独立 loopback HTTP A2A peer（真实 Agent Card、Message Send、Task GET），不调用外部服务。
- 入站消息持有稳定的协议 Task/Context ID，与内部 root ID 不同；实际 managed Worker
  运行 Prepare、两个远程节点和 Join，外部 peer 的 503 模拟网络/远端读取失败。
- 第一 CP 结束前保存已知 remote Task ID，将 Worker registration 显式设置过期，真实 lifecycle
  sweep 观察 `REMOTE_OBSERVE_CANDIDATE`。第二 CP 恢复后 lease epoch 提升，
  Session/Workspace/Control Task ID 不变；旧 Worker 被拒，远程仅 GET，不重发。
- 第三 CP 保留 Task/Inbox 和两个完成凭证，重复 completion 返回历史 receipt；
  其他 Agent 的 Trace 返回 404；终态 A2A subscription 拒绝，GetTask 正常恢复。
- 验证 5 个 Task、5 个 attempt（一个重试）、4 个独立 Session、1 个共享 Workspace、
  2 个 remote interaction/各 1 次 POST、1 个 root delivery；Trace 的 finding 已解决，
  Inbox ACK 与完成事件分离，必须调用显式 ACK。
- 模拟的是应用 context 停止/启动、真实 HTTP 503、数据库记录过期与重领，
  不是 OS kill -9、机器宕机、跨数据库灾备或真实业务外部写入。此前 M3 效果对账、
  M12 native checkpoint、M14 撤权、M16 GC、M17 scope/并发等继续由全套回归验证。

## 4. 可复现验收

```bash
bash scripts/verify-poc.sh pg18
bash scripts/verify-poc.sh pg14-legacy
# 依赖已缓存后
bash scripts/verify-poc.sh pg18 --offline
```

依赖：JDK 25、Maven、满足 dsh-worker/package.json engines 的 Node、npm、非 root 用户。
脚本使用 lockfile 安装 Node 依赖（不运行安装脚本），运行 Node suite，再 clean/test 全量
`embabel,agentscope,dsh` Java profile。可以通过 `MAVEN_REPO_LOCAL` 和
`MAVEN_SETTINGS` 指定本地构建缓存及 Maven 配置。CI 默认不使用缓存和 provider secrets，
`POC_OPENAI_ENABLE_LIVE=false`、清除已知 API key 环境变量，仅 Surefire 常规测试，
不执行 M5 真实付费的 *IT 或 `run-live-comparison.sh`。Mockito 使用固定 Maven
依赖作为 JVM 启动 javaagent，避免受限环境中动态 attach。

CI 使用 `.github/workflows/acceptance.yml`：针对 pull_request 目标为 main 或 poc 分支，
两版本独立矩阵，单次 job 限时 15 分钟，最小只读 token，不保留 checkout credential，
官方 actions 固定 commit SHA。失败主动暴露，保留合成测试 Surefire reports 7 天。
不自动 merge、不自动部署、不要求任何真实 API key。触发 CI 与 hosted runner 实际通过
是两件事；只有实际 run 成功才能报告通过。

实际验收（2026-12-29，Linux amd64）：JDK 25.0.5.1、Maven 3.9.12、
Node 24.24.0、Spring Boot 4.2.0；真实数据库版本来自应用 DataSource。

| 脚本目标 | 数据库 | Java | Node | 失败/错误/跳过 |
|---|---|---:|---:|---:|
| pg18 | 18.7 | 88 | 4 | 0 |
| pg14-legacy --offline | 14.25 | 88 | 4 | 0 |

总计 184 次执行通过（同一 92 项验收分别运行两个数据库版本），新增 1 项集成测试。
全程没有真实模型调用。CI YAML 结构及四个固定官方 Action 的输入参数已核验；
远端 hosted runner 状态另见 PR checks。

## 5. 试点前剩余工作

- 生产身份/租户与 PDP/PEP、真实安全 Sandbox/文件服务、真实业务效果 adapter 仍待建设。
- PostgreSQL：真实升级迁移、HA 与恢复演练、权限、数据保留及性能。
- 选择一个具体、合成的小业务闭环并定义业务确认人、授权范围和实际写入边界；
  不应把 90 余组 PoC 测试等同于生产上线资格。
