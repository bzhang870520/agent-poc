# R004 · Harness 插件生命周期、Cordis / OSGi 与控制面边界（历史研究补录）

- 历史范围：2026-11-05 企业 Harness 选型、2026-12-23 Cordis/OSGi、2026-12-26 DSH rc.1 研究；2026-12-29 复核。
- 对照：[M19 9cfe2075ae2479474012d02f2ca706055edb8600](https://github.com/bzhang870520/agent-poc/commit/9cfe2075ae2479474012d02f2ca706055edb8600) / [ADR-06](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/docs/adr-06-tech-stack.md) / [M11](https://github.com/bzhang870520/agent-poc/blob/9cfe2075ae2479474012d02f2ca706055edb8600/docs/implementation-m11.md)。ADR 已确定接口/DI/型化注册机制优先；本补录细化为何以及何时需要插件热替换。
- 公开源：[DSH 0.4.0-rc.1 固定 a27af8b2726eccfcbdbffc1c79b5100248bb81bc](https://github.com/deepseek-ai/deepseek-harness/blob/a27af8b2726eccfcbdbffc1c79b5100248bb81bc/README.md)、[其内置 Cordis 文档](https://github.com/deepseek-ai/deepseek-harness/blob/a27af8b2726eccfcbdbffc1c79b5100248bb81bc/vendor/cordis/README.md)、[DSH safety notice](https://github.com/deepseek-ai/deepseek-harness/blob/a27af8b2726eccfcbdbffc1c79b5100248bb81bc/SAFETY.md)、[OSGi Core Release 8 §3 Module](https://docs.osgi.org/specification/osgi.core/8.0.0/framework.module.html)、[§5 Service](https://docs.osgi.org/specification/osgi.core/8.0.0/framework.service.html)。
- 以上为源码/规范参考，未运行 OSGi/热升级对照；本项目 M11/M19 已运行真实 DSH/AgentScope 固定适配器，而非生产完整 Harness。

## 事实与区别

DSH 使用插件化 Cordis 组合，官方 rc.1 仍为开发者预览、可能发生不兼容变化。Cordis 将 Context、Service、Registry、Fiber lifecycle 结合，处理依赖、作用域、激活与清理。OSGi 规范的 JVM Bundle 模块有 manifest/import-export 与类加载部署约束；Java Service Registry 有接口、属性、查找、生命周期与 scope。它们解决相邻但不等价的问题。

| 维度 | Cordis（TypeScript/ESM） | OSGi Core 8（JVM） |
|---|---|---|
| 组件 / 依赖 | Plugin/Context 与服务依赖 | Bundle 模块、包导入导出与 Service |
| 动态服务 | 作用域中可见的 service、依依赖生命周期清理 | 多接口注册、property/filter、service event、singleton/bundle/prototype scope |
| 重点 | Runtime 内的可组合机制与插件生命周期 | JVM 部署模块、类加载与动态服务标准 |
| 不天然提供 | 业务 Agent/身份授权、跨进程状态迁移、OS sandbox | 同样不替代企业任务权限、跨租户业务隔离或恶意代码沙箱 |

本项目控制面使用 Java/Spring DI 和显式 RuntimeAdapter，不应为了学习 Cordis 把全部 Worker Runtime 强制迁入 Java，也不因 JVM 模块框架可热替换就把所有组件拆为独立 Pod。模块边界、部署拓扑和安全边界是三条轴。

## 推断与验收（非已实现）

- 固化 Worker 启动时有效的插件/Runtime 配置（profile、版本、overlay 顺序、能力版本、上下文 checkpoint 格式）摘要；同一 attempt 不因配置热变更无声切换运行语义。依赖变更影响下一次安全绑定；外部操作必须依照 Q001/M3 对账。
- 控制面只负责强类型的 Task/身份/Capability/WorkerBinding/lease/event；Runtime 插件决定 loop、model、tools、memory；Workspace 文件版本与 Sandbox/OS 权限分开。插件“可发现”不等于策略允许工具执行；业务 capability 不等同于 Java 服务或 Node 插件。
- 应先做 typed extension registry 的注册/注销、依赖缺失、显式版本切换和清理测试：缺依赖不开放服务；在途 lease 保持已记录 binding，新的请求按新版本解析；旧回执不会因为新组件加载而被解释为新调用。只有实测需要第三方独立 JAR 装卸、多个冲突包版本共存或插件热替换，才比较 OSGi/PF4J 实现。
- 反例：卸载旧 AgentLoop 并装载新版本时，在途工具外部调用可能已提交；组件清理、Session 兼容或 Pod 重启皆不能证明外部效果未发生，必须保留 receipt 并冻结重派。另一个反例是同进程 plugin 能接触本机资源，依赖/类加载作用域不能替代受管 sandbox 与实际资源 PEP。

**后续留项**：插件运行配置摘要和兼容矩阵、真实资源隔离/凭证出口、热替换对正在执行的工具和 native Session 的故障测试；当前无需扩大控制面职责，也不声称已完成上述验证。
