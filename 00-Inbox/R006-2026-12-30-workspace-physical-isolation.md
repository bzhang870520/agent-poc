# R006 · Workspace 实体权限与物理资源世代：DSH rc.2 / Conductor 0.1.58（2026-12-30）

## 独立增量及范围

- DSH [0.4.0-rc.2](https://github.com/deepseek-ai/DeepSeek-Harness/releases/tag/dsh-v0.4.0-rc.2) 于 2026-12-29 发布（候选版，tag commit 29eaced）；对照 rc.1 a27af8b2726eccfcbdbffc1c79b5100248bb81bc。
- Microsoft Conductor [0.1.58](https://github.com/microsoft/conductor/releases/tag/v0.1.58) 于 2026-12-29 发布（tag commit 92fae6e），[合并 PR #761](https://github.com/microsoft/conductor/pull/761) 2026-12-28。查阅固定 tag 的实际实现与维护者验证。
- 项目基线：[M20 fd0de19ab37cffa5be697be19ecceed2730aa895](https://github.com/bzhang870520/agent-poc/commit/fd0de19ab37cffa5be697be19ecceed2730aa895)、[CI 52504965208](https://github.com/bzhang870520/agent-poc/actions/runs/52504965208)。后续本地源码不在远端，本文不作结论。R003 已覆盖数据库引用感知 GC，R004 已覆盖插件生命周期/版本。本篇仅新增物理读写与资源实体身份的明确反例，不是 Outbox 新决策评审。

## 一、DSH：真实写入主机决定新文件默认权限

[迁移指南](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.4.0-rc.2/docs/upgrade-guide/v0.4.0-rc.2/new-text-file-permissions/guide.md)、[文件操作源码 L475–535](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.4.0-rc.2/packages/util/file-operations/src/index.ts#L475-L535)、[共享文件操作契约](https://github.com/deepseek-ai/deepseek-harness/blob/dsh-v0.4.0-rc.2/packages/util/file-operations/README.md)（源码 blob 31bfc8f38e9aab59854f62e0028ccfccfdbf3a1e）：

- POSIX 新 text 文件从请求模式 0600 变为 0644，受实际写入主机 umask 约束；新 byte 文件仍请求 0600，替换时保留目标权限。SSH / remote exec 的有效 umask 是写入端而非客户端。
- 共享 writer 在目标附近创建 0700 私有 staging 目录，先独占打开空文件并读取 umask 后最终 mode，再把临时文件调整为 0600、写入并同步、恢复最终 mode，最后链接或重命名发布。可选 no-replace 防止覆盖，提交成功后临时目录清理错误不倒推写入未发生。
- 这一设计考虑的是受控文件共享及避免半成品曝光，不是租户隔离。0644 文件位于可遍历共享目录时其他本机主体可读。即使 0600 / 0700，使用同一 OS UID 的两个 Worker 也不能靠 mode 位相互隔离；Windows ACL、远端挂载与容器/云文件服务需分别核验。当前文件工具文档还明确并发锁由 provider 负责，公共 file operation 不是跨主机锁。
- 项目 [M11](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/docs/implementation-m11.md#L29-L38) 仍固定 rc.1；[dsh-worker/run.mjs](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/dsh-worker/run.mjs#L87-L117) 只安装一个固定只读工具，没有 DSH 文件工具。故此不是已证实的现有 fixture 漏洞；也不能用它的绿测证明未来引入 FS 插件后仍隔离。

## 二、Conductor：名称不等于实际执行资源身份

[0.1.58 源码](https://github.com/microsoft/conductor/blob/v0.1.58/src/conductor/execution/docker.py#L1794-L2009)（blob 5b15a4a5eabf9938ce478ae58bb77d54c68e2f8d）：

- attach_run 校验 workspace identity、run 与 volume labels，并查找仍存在的执行容器；旧 runner/exec 尚在时拒绝 attach，而不是默认上一轮停止。
- finalization 检查实际容器 metadata/labels、完整 64 字符容器 ID，与已确认 ID 对照，遇到同名替代容器跳过；volume 清理仍是核验 labels 后按 volume 名称删除。两次检查之间的外部变化、跨进程晚到的旧 cleanup 仍不能仅凭名称/label 排除。
- PR #761 作者报告 30 个 Docker Engine 29.10.1 integration tests 通过、2 个 remote daemon tests 未运行。维护者要求在 staging/dispatch 之前替换容器名称而非仅清理后替换；作者报告改用真实 ID 断言并验证替代对象未受影响。PR 明确未新增分布式锁；截至查阅，进一步跨 resume 的晚到清理是 [draft #768](https://github.com/microsoft/conductor/pull/768)，不能算已交付能力。另见 0.1.58 的按 run-id 精确选择 checkpoint，避免同 workflow 的另一运行被当成恢复对象；选对 checkpoint 不证明可以安全挂回物理资源。

对照项目 [M16](https://github.com/bzhang870520/agent-poc/blob/fd0de19ab37cffa5be697be19ecceed2730aa895/docs/implementation-m16.md#L45-L48)：用数据库锁与 tombstone 回收终态未引用 stage；并不删除外部文件、volume 或实际 Sandbox。现有旧 lease 拒绝结果提交不等价于旧物理进程已失去文件读写能力。

## 三、设计差异与可验证验收（推断，尚未执行）

保持 logical Workspace/Artifact version、WorkerBinding/lease epoch、physical resource incarnation、实际写入 OS/沙箱主体四种信息分离。建议将物理 allocation receipt 绑定受信存储域/host/daemon 世代、实际对象 ID、Workspace revision、attempt、隔离配置与资源租约；同一个 Workspace 的多个 Session 共享读权限需显式授予，写入走独立 staging 或受控版本写入。应用层拒绝旧 lease 时仍需要在真实资源边界阻止旧进程接触新数据。对于外部删除使用受控管理者、具有代次条件的删除与引用 claim；若后端只有可复用名称且不能原子检查并删，不应承诺安全的自动跨主机回收。

1. **文件权限差异**：使用两个不同 UID 的合成用户；相同共享目录分别以 022/077 mask 通过实际 DSH rc.2 text writer、bytes 路径生成合成文件，捕获最终 mode、直接读取结果和替换原 mode。不同部署主机重复验证；半写入期间禁止访问 staging 内容。另以两个同 UID 进程做反例，证明不能把 0700 当作两租户隔离。
2. **真实授权与存储**：A 的 lease 失效后 B 以新 incarnation 领取同 logical Workspace；旧 A 保留实际运行进程。分别尝试直接读、写 B 的新物理对象（含文件 broker/挂载）、旧 publish 和旧 delete，而不是只检查 Task completion。预期未获授权的读取写入/删除均阻断，发布记录和文件摘要均不变化。若现有方案无法隔离同 UID，先采用独立 UID/私有沙箱或 broker，不开放物理共享写。
3. **同名替换**：在独立合成 Docker 环境中产生 A 的资源，故障注入点是 CP/Worker 记录 create receipt 后、第一次 staging/dispatch 前，以及旧 cleanup 晚到前。用同名不同 ID 的 B 替代对象；检查真正的启动、复制、执行、停止和删除目标，替代对象和合法新引用不被影响。原进程尚存或无法核验 owner/代次时拒绝 attach；禁止用清理成功推断外部业务副作用未发生。对 volume 按名称删除的检查-执行窗口必须单独测试，不能以容器 ID 结果代替。
4. **成本/兼容**：记录隔离冷启动、物理复制量、显式授权/回收时延，比较 per-attempt 私有目录与按策略共享只读 mount。保持当前固定 rc.1 read-only fixture，先复跑 M11/M19，再单独验证 rc.2 FS-enabled profile；不要因一次上游修复自动扩大权限或开放任意文件能力。

推荐采纳上述物理边界的验收原则；不引入新的组件/共享挂载，直到用户场景需要。外部实现未在本次独立运行；无生产多租户/分布式资源回收证明。
