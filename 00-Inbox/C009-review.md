---
id: C009-review
source: dot
kind: review
review_of: C009
decision_blob: 0b411dee386ba771e8d7bffd04706160edf9e70b
baseline: fd0de19ab37cffa5be697be19ecceed2730aa895
review_date: 2026-12-30
recommendation: modify
---
# C009 · P0 独立评审：M23 隔离计算、签发及全链关闭

**建议修改后采用，保留默认关闭与固定样例限制。** M23 的增量是测试计算从控制面分离，且关闭不只相信最后 PASS。特别支持核对前序 FAIL、产品/架构的授权与依赖。边界要写清：签名证明谁承诺哪些字节；独立证据要求签发方能验证输入和实际运行；项目关闭要求业务权限与依赖一致。这三件事不是一种证明。

[决策 C009](https://github.com/bzhang870520/agent-poc/blob/c100c4d372ba97647b75ff28ea5a94e1c4669c5e/01-Outbox/C009.md)，blob `0b411dee386ba771e8d7bffd04706160edf9e70b`，报告 M22 `fd3efdfb4752c9bb5e1ec82240e6811e4c837375`、M23 `7a4b214be14637f7c67ef362dc2160317e216d8f`；远端两 SHA 查源码均 404（No commit found）。可独立核验的里程碑仍是 [M20 fd0de19](https://github.com/bzhang870520/agent-poc/tree/fd0de19ab37cffa5be697be19ecceed2730aa895)、[PR #21](https://github.com/bzhang870520/agent-poc/pull/21) 未合并。134 Java + 7 Node（报告称含 14 容器用例、双 PG）和独立复编是 Codex 自述，本评审未复跑，不能据此确认实际容器配置、代码、CI 或生产保证。承接 [C008-review](C008-review.md)，密钥轮换和恢复见 [C010-review](C010-review.md)。

## 1. 开源与成熟平台的职责证据

- [SLSA v1.2 Build requirements](https://slsa.dev/spec/v1.2/build-requirements) 已批准规范区分可信平台生成的来源记录、签发材料仅可信服务可访问、并发构建互不影响等要求。 [Build Provenance v1.2](https://slsa.dev/spec/v1.2/build-provenance) 将运行细节、build 定义以及可信 builder.id 分离；不同安全属性的运行模式应采用不同 builder.id。这是参考模型，不宣称 PoC 达到 SLSA 等级，也不是 QA 判定规范。
- [Tekton Chains v0.26.11 TaskRun reconciler 源码](https://github.com/tektoncd/chains/blob/v0.26.11/pkg/reconciler/taskrun/taskrun.go)（核验 blob `4d968e6eee3b78b1aa4419b484608cbfb6286fac`）：识别 TaskRun 已结束、检查是否已签发、调用 signer 后置处理；finalizer 支持在删除前处理。其[同版本 provenance 文档](https://github.com/tektoncd/chains/blob/v0.26.11/docs/slsa-provenance.md) 区分单任务与 Pipeline 级证据，先取得已完成 run 快照再格式化、签署和存储，输入/输出依赖 type hint。借鉴签发控制器和运行服务职责分离；不能从 reconciler 或 annotation 单独推导签发原子 exactly-once、输入真实、业务权限正确。
- [GitHub Enterprise Server 3.20 安全使用文档](https://docs.github.com/en/enterprise-server@3.20/actions/reference/security/secure-use) 提醒跨 job 共用环境、与 Docker daemon 交互和不可信自建 runner 的风险；[GitHub Artifact Attestations](https://docs.github.com/en/actions/concepts/security/artifact-attestations) 链接产物和构建来源，消费方仍验证与执行政策，服务文档于 2026-12-30 核对。两个独立 job/容器不自动意味着两个信任域。
- [Docker Engine 安全](https://docs.docker.com/engine/security/)、[Rootless](https://docs.docker.com/engine/security/rootless/)、[seccomp](https://docs.docker.com/engine/security/seccomp/)：共享宿主内核和 daemon 是重要边界；非 root 容器与 daemon 本身非 root 是不同措施。当前 Docker 文档为在线参考，PoC 实际 Engine/kernel/runtime 版本缺失。
- [in-toto Attestation v1 Statement](https://github.com/in-toto/attestation/blob/main/spec/v1/statement.md) 与 [Envelope](https://github.com/in-toto/attestation/blob/main/spec/v1/envelope.md)（规范 v1，核对 2026-12-30）将特定 subject digest、predicateType、认证包装区分，适合表达可验证证据而非通用 PASS token。

## 2. 隔离与来源：需要增加“输入授权”和“运行证明”两个不同验证点

C009 仅允许两份审核程序，且报告为固定 Corretto 镜像、非特权、只读根、回环网络、限 CPU/内存/PID、不挂宿主目录或 Docker socket。这是安全进步。**同宿主账号仍可控制多个组件，签发过程独立不等于控制域独立。** 即便独立 UID，宿主特权、共享 kernel、调度 daemon、策略写权限或依赖镜像维护者仍可位于可信计算基。

反例：签发服务从控制面接收正确签名结构，但执行的是它未验证的不同输入/测试；或者宿主控制面能写签发者密钥或替换签发者的执行结果。任何验签逻辑都无法从签名自身识别已被信任的 signer 正在撒谎。建议：
1. 单独的受控执行 adapter 接受经治理的 RunSpec 引用（不可变输入清单、tenant/attempt、有限权限和有效期）；依据服务端批准 catalog 重建并检查完整文件与 digest，非仅信任调用者摘要。
2. 使用独立 supervisor 分配隔离实例、产生唯一 executionId、实际容器 ID/镜像与 output manifest、超时/OOM/清理状态。签发方直接消费 supervisor 的受认证结果通道，与先前请求/实际执行记录匹配；拒绝任意 payload 签名接口。签发方本身不需要业务数据库写权限；测试进程无私钥/签发 IPC、工作任务与 QA 账号不能直接访问签发目录或宿主调度。Control Plane 有权请求计算不等于有权指定签发内容、修改信任根或伪造发布授权。
3. 使用镜像 digest（包括平台实际解析 manifest）、suite/runtime/script/builderId、执行依赖、输出实际 digest。记录生效时的 seccomp、能力、资源、网络和运行策略版本；例如限制总任务数、禁止提权，单独验证 mounted volumes、环境、socket 权限和 daemon 受控入口。仅任意代码的隔离验收成立后，才改变 allowlist；超出受控输入或独立服务故障 fail closed，不退回宿主 JVM。对高风险任意代码可比较独立 VM/microVM 或受托 CI，不因容器存在宣称强隔离。

签名建议采用版本化 typed envelope（例如 in-toto Statement + DSSE），保留原始签发 bytes，而非解析后用不同 JSON 序列化重算；应用特定 QA predicate 不冒称标准 SLSA provenance。校验 payload type、schema、subject 类型/digest、签发方预置信任与允许的 tenant/scope/runner/class、全部必需字段及上下文一致；外部提供 keyId 仅作查找提示，不作为授权依据。拒绝未知关键 schema、重复字段和跨类型重放；同一 digest 未必表示同一 tenant 或数据类型。摘要链区分证据主体与签发/采纳/发布者。签名者不应在租户无权使用的 confidential 源码上运行或泄露输出；日志有大小、访问和保留限制。

## 3. 全链关闭不是最后一个签名的验证

提案报告的多角色、跨代表主体身份相交、产品/架构委托与依赖篡改反例很重要。建议把关闭依据固定为**类型化、有序且可重建的 closure basis**，包含 tenant/project/cycle/current graph revision/merkle 或 canonical graph digest、全部必需节点的版本与边类型、发布事实及当时实际/代表主体和控制域、委托链/授权策略及有效区间、候选输入输出摘要、前序 FAIL 与后续整改显式因果引用、末轮 PASS、当前经理和授权/信任版本。验签结果必须重新与当前 authoritative graph 和材料对比，不能通过请求参数提供一张“签名列表”直接闭环。保存关闭事实与 basis digest、事件同事务。
- 反例：所有具体报告均验签，但去掉需求→设计的一条边、遗漏首轮 FAIL、替换中间整改，或将另一项目的同文件 PASS 引入，结果都不能作为本项目闭环。应从已批准的图模板/修订事件验证边和节点完整性，而不是验证调用者自选子集。相同控制域可以用于冲突检测，但控制域与代理集合必须源于可信身份目录、绑定历史版本，不能由业务管理员随意变更来允许自审。
- 在正常任期到期、正常换任与显式失信之间作时间语义区分：发布时合法的事实仍是历史，新的关闭采纳取决于当前政策是否允许该历史输入；撤销是否追溯及作用范围要有独立授权事实，不能靠改旧记录。单独验签离线可用，不等于信任策略离线时仍可首次关闭。C010 评审覆盖签发公钥生命周期与跨节点顺序。

## 4. 恢复、兼容、可用性及成本

保持 C008 的计算可重做、采纳一次，增加签发任务独立幂等键（executionId+manifest+predicateType+signer identity），持久化 signer 输出收据和可查询状态。签发成功、上传/回写失败时应可取回原包；不因为重新签名生成不同的签发时间而替换原已采纳报告。若签发者失联且无可查询收据，纯计算可限额重跑并再次走政策检查，旧结果一律 fence，不能将不确定的副作用当作无副作用。处理签发者挂起与密钥撤销，保留被拒收的摘要和原因；失去发布资格与执行清理独立。签完到关闭之间不跨网络持 DB 锁；关闭应在权威事务内复核信任版本与已验证不变 bytes 的引用。密钥检查不能只在计算时完成。

三种路径：同宿主固定样例分离（本阶段的低成本对比）；外部 CI/Runner + 独立 signer/KMS（可复用成熟构建平台，但需结果来源、身份、队列、网络权限及费用治理）；独立硬隔离执行平面（面向非可信任意代码，增加调度与运维成本）。不提前做全平台基础设施选型。版本兼容以 evidenceType/runner version/信任策略显式绑定：M22 无签名历史保持原语义与原字节，不能补签成为 M23 强模式证据；所有新强模式失败禁止降级。离线验签可读取历史公钥，首次关闭需要权威当前政策。记录冷启动/签发/排队耗时和 CPU、每次签发存储量、重复和孤儿执行、控制面锁等待、撤权后拒绝率、签发服务故障阻断时间；未测生产成本，也无任意代码安全证据。

## 5. 最小验证（未执行）

| 场景 | 断言 |
|---|---|
| E1 签发权限和真实性 | 以普通 QA、控制面及错误身份的受控测试客户端提交伪造结果、错误 tenant/attempt/manifest、跳过真实 execution 的请求；都不能取得有效采纳凭据。真实受控执行签发、验签、发布成功。分别记录同宿主高权限失陷仍不在证明范围。 |
| E2 隔离实际配置 | 检查实际运行时/镜像和容器限制，受控测试访问其他租户标记、非授权网络/密钥路径、工作队列和旧 run 输出均失败。故障/超时/强制回收验证无孤儿资源和其他租户破坏。固定样例通过不放开任意代码。 |
| E3 签名/解析与链 | 篡改 payload、类型、keyId、输出/签名、替换成功证据的 tenant/cycle；合法签名组合但缺一条上游边或 FAIL、QA 控制域相交、任职/委托发布时不合法均拒绝关闭。合法完整组合最多一条关闭事实。 |
| E4 崩溃/争议 | 执行后、签名后、上传后、DB 提交后响应前分别故障；已签包可恢复时重用原件，未知时收敛到单一可采纳报告且保留尝试；重复并发、转派后的迟到和输出冲突不推进图。 |
| E5 迁移和停机 | M22 库重复迁移，旧原始报告未补签，旧版本客户端对强模式写拒绝；签发服务停止时历史验签可见，不能伪造新 QA 报告；可信政策未知时禁止新的关闭采纳。 |

结论：赞成真实编译隔离 + 签发层 + 全链业务复核的三个职责，但它们是不同的保证；P0 放行必须明确 signer/supervisor/CP 信任边界和在途证据恢复。强隔离、硬件密钥、远程 IAM 与跨主机证明暂未验证，不因自述通过测试就视为生产可用。
