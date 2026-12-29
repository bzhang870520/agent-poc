# agent-poc

Enterprise Agent control-plane proof of concept. 当前实现 M0/M1/M2/M3/M4/M5/M6/M7/M8/M9/M10/M11/M12/M13/M14/M15/M16/M17/M18/M19/M20（项目研发协同场景），Java + Spring Boot + PostgreSQL。

- [架构总览](docs/control-plane-v0.1.md)
- [最小 PoC 范围](docs/integration-review-poc-v0.1.md)
- [M1 运行与验收记录](docs/implementation-m1.md)
- [M2 TaskGraph / A2A 验收记录](docs/implementation-m2.md)
- [M3 授权、审批与恢复验收](docs/implementation-m3.md)
- [M4 GOAP 与 TaskGraph 验收](docs/implementation-m4.md)
- [M5 Embabel Adapter / LLM 对照](docs/implementation-m5.md)
- [M6 动态 TaskGraph 重规划验收](docs/implementation-m6.md)

- [M7 A2A 耐久派发与恢复验收](docs/implementation-m7.md)

- [M8 入站 A2A、SSE 与 Message Gateway 验收](docs/implementation-m8.md)

- [M9 Worker Gateway、Runtime Adapter 与恢复验收](docs/implementation-m9.md)

- [M10 受管 TaskGraph 与 AgentScope Harness 验收](docs/implementation-m10.md)

- [M11 AgentScope / DSH 跨语言 Harness 验收](docs/implementation-m11.md)

- [M12 Session 原生检查点、Workspace 版本与恢复验收](docs/implementation-m12.md)

- [M13 Workspace 共享、隔离写层与版本提交验收](docs/implementation-m13.md)

- [M14 跨 Agent Workspace 授权、最小权限与撤权验收](docs/implementation-m14.md)

- [M15 Task 生命周期、安全终止与效果对账边界](docs/implementation-m15.md)

- [M16 生命周期巡检、恢复候选及引用感知 GC](docs/implementation-m16.md)

- [M17 Task 审计与一致性链路视图](docs/implementation-m17.md)

- [M18 集成验收、数据库版本与 CI](docs/implementation-m18.md)
- [M19 独立端到端演示（操作说明与证据）](docs/implementation-m19.md)
- [M20 项目管理 Agent 协同（Capability Registry 研发）](docs/implementation-m20.md)

### 直接运行 M20 合成项目管理场景

```bash
bash scripts/run-demo.sh project
```

5 个不同角色 Agent 身份，真实 GOAP 生成项目工作图，4 个初始交付项。
首轮独立 QA 发现缺陷后追加整改与复测（6 个角色所有的 Control Task）；
最新版本通过后项目负责人显式关闭。打开输出目录中的 `review.html`，查看实际角色、
项目图修订、交付物、QA 结果与关闭凭证。角色客户端为确定性 fixture，非真实模型或生产研发系统。

### 直接运行 M19（无 API Key）

```bash
bash scripts/run-demo.sh both
# 单独运行：a2a（含 503 / Lease 恢复）或 plan（Embabel GOAP）
```

每条场景使用全新的本地嵌入式 PostgreSQL 与随机 fixture 身份，通过 HTTP 运行
真实 AgentScope / DSH（脚本模型）、两个 loopback A2A Peer、Task Trace 及独立 Inbox ACK。
运行成功后打开输出目录中的 `review.html`，也可查看 `receipt.json` / `trace.json`。
不会连接用户已有数据库、调用真实 LLM 或部署服务。

快速验收（JDK 25、Node 24.22.3+ 同一主版本或兼容版本、Maven、非 root 用户）：

```bash
bash scripts/verify-poc.sh pg18
bash scripts/verify-poc.sh pg14-legacy  # 旧版兼容性回归，不用于新部署
```

本项目使用完全合成数据和 fixture 身份，不可直接用于生产。
