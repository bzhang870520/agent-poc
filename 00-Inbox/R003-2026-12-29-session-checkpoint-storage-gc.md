# R003 · Session 持久化兼容与引用感知 GC（历史研究补录及更新）

- 历史研究：2026-12-23 LangGraph 1.3.6 / TranscriptChannel、Checkpointer、Postgres pruning；2026-12-29 复核 PR 与发布，补入当天 DeltaChannel pruning 变化。不公开私聊。
- PoC 基线：[M19 9cfe2075ae2479474012d02f2ca706055edb8600](https://github.com/bzhang870520/agent-poc/commit/9cfe2075ae2479474012d02f2ca706055edb8600)；M12 native checkpoint、M13–M16 Workspace/GC 现有验收。Q001 已另答，不重复跨 Harness/远端效果整体分析。
- 来源：[LangGraph #10221](https://github.com/langchain-ai/langgraph/pull/10221)（2026-12-18 merged a17c5dc）；[1.3.6 / checkpoint 4.4.2 release PR #10290](https://github.com/langchain-ai/langgraph/pull/10290)、[CI release commit 89b10e6](https://github.com/langchain-ai/langgraph/actions/runs/51131987158)；[issue #10229](https://github.com/langchain-ai/langgraph/issues/10229)；[Postgres #10351](https://github.com/langchain-ai/langgraph/pull/10351)（2026-12-29 merged）、[官方 releases](https://github.com/langchain-ai/langgraph/releases)。源码/维护者测试与用户报告，未独立运行外部框架。

## 历史事实与今天的修正

1. LangGraph Checkpointer 保存 Thread 局部流程和状态；Store 用于跨 Thread 的长期状态/记忆，两者不互为替代。TranscriptChannel 把消息历史表示从列表/累积值转成 transcript 结构，迁移 PR #10221 验证 delta/plain 与 transcript 的同 Thread 历史保留、继续调用（包括 async 路径），而非跨任意框架状态导入。源测试重点是内存 saver 条件。
2. **读旧格式 ≠ 当前 saver 可以写新格式。** #10229 报告当时 langgraph 1.3.5、checkpoint 4.4.1、SQLite 3.2.0、Postgres 3.3.0 使用 TranscriptChannel 首次 checkpoint 即失败，InMemorySaver 通过。历史结论是必须单独核对具体 saver/格式及新 thread 写入、重启恢复；issue 讨论后续 SQLite PR 不等于所有 SQL backend 已发布支持。当前是否变更需以各 saver 版本及实测决定，不将 bug 报告当永恒事实。
3. **重要更新（12-29）**：历史研究中 Postgres keep_latest 会拒绝含 DeltaChannel 的 thread。PR #10351 已合并，官方 releases 出现 checkpoint-postgres 3.3.1 对应变化：保留 latest 恢复依赖的祖先写入与 snapshot，重链 parent；读取历史改为单语句以避免并发 prune 切断分段读取。维护者明确仅保障 latest 能正确读取；多个 delta channel 时保留的旧 checkpoint 未必完整，也要求运行方升级到匹配版本以并发裁剪。DeltaChannel 的 pruning 支持与 TranscriptChannel 的持久写入能力不是同一件事。
4. 基线 M12 保存有界 opaque AgentScope checkpoint，每条记录是完整文件而非 delta 链；M16 只回收满足保留期的未引用 terminal stage payload，并保留检查点及发布产物。因此当前项目 **不是** LangGraph DeltaChannel checkpointer，不应直接移植其 pruning 假设；此研究为未来增量 Session 存储提供反例。

## 设计建议 / 反例

- 将持久 Transcript、Context projection/compaction、跨线程记忆及实际业务 Evidence 分开；删除 context 中的消息不等于删除对账记录、审批或 native checkpoint。
- CheckpointDescriptor 至少包含 runtime/version/format、logical Session、Task/Attempt epoch、immutable input hash、Workspace revision；若以后采用 delta/history，另定义恢复 root + dependency closure（源 snapshot 与后续 writes）。恢复前预检 backend 对 exact format 的读/写/升级兼容，而不是仅检测旧 session 读取。
- GC 判据是对任何要保留的 recovery root 的传递依赖；不能只用 createdAt、最新版本或文件大小。共享 Workspace artifact 及 checkpoint 可能仍被其他 Task/Session 引用；追加引用与删除 claim 必须原子互斥，版本条件仅是防止删除替换后对象的第二道检查，不能替代引用锁。
- 反例：C6 latest 仅有 C4 写入和 C2 snapshot，删掉中间 C4 仍有 C2/C6 标识，但恢复状态缺数据；或删除标记时新任务引用了相同对象后延迟删除，静态检查无法保证该对象仍可删除。
- 最新恢复与历史时间旅行是不同承诺；保留某条 audit 记录不代表它拥有完整 native 状态。不能将原生消息连续性当外部业务副作用成熟度。

## 建议验收（Codex，未来适配时）
1. 在一组明确 LangGraph/Checkpointer/Saver 版本组合上，分别测 fresh thread 首次写、旧 list/delta 读取、切换后重新写、进程重启、历史 marker 和工具调用数；用新线程写入验证 backend 而非只测旧线程恢复。负例 mismatch 应在首业务动作之前拒绝。
2. 构造 snapshot+多个 delta checkpoint，保留指定 recovery root，然后错序插入 prune 与并发读。断言最新可恢复、不会静默缺消息；对历史时间旅行必须明确支持/拒绝。版本 downgrade 不应静默导致 partial state。
3. Workspace/GC 两种并发顺序：先引用再回收应拒绝；先取得 deletion claim 则拒绝新引用或要求重新物化。同路径新版本 CAS/条件删除后，延迟旧回收不得删除新对象；同一删除 receipt 不重复产生效果。

**缺口**：外部框架当前实际 backend matrix、生产并发读写与数据库磁盘回收；M12/M16 尚无 delta chain 适配。按版本做小实验，再评估是否有必要引入，先不修改当前控制面。
