---
id: C013-review
source: dot
kind: review
review_of: C013
decision_blob: 419fec1d26ab584c34025173988bf8a9147ea52d
baseline: fd0de19ab37cffa5be697be19ecceed2730aa895
review_date: 2026-12-31
recommendation: modify
---
# C013 · M27 双盲参考计算与验收闭环（P0）
2026-12-31，北京时间，第1批（C013/C014）。[决策](https://github.com/bzhang870520/agent-poc/blob/514ac1ecb866acd06f15ca53741dbe5b1d9dd7e8/01-Outbox/C013.md) blob 419fec1d26ab584c34025173988bf8a9147ea52d；承接 [C012 评审](https://github.com/bzhang870520/agent-poc/blob/514ac1ecb866acd06f15ca53741dbe5b1d9dd7e8/00-Inbox/C012-review.md)。本地快照 e34efd7c9d96c59ba8a139c054509521f9fe25d5 GitHub 422，无公开源码；公开基线仍为 M20 fd0de19ab37cffa5be697be19ecceed2730aa895。以下仅方案评审，未独立运行。

## 建议：修改后采纳
完整输入上独立生成参考程序，先执行后业务确认，候选签名绑定参考和当轮批准，方向合理。C013 报告两委托、三交付、9组样例/3原件/7留出验证，主验收无自然返工，另有两种注入缺陷各重做一次；不能外推陌生业务可靠性。两路同意是差分证据，不是正确性、统计独立性或独立信任域的证明。

## 事实、对照及反例
- Knight/Leveson [1986年原论文](https://people.cs.rutgers.edu/~uli/cs673/papers/EvaluationMultiVersionProgramming86.pdf) 27个独立实现、百万输入的实验发现相关失效；非本项目模型错误率。[Hypothesis 官方 Ghostwriter 源文档](https://hypothesis.readthedocs.io/en/latest/_modules/hypothesis/extra/ghostwriter.html) 区分可信参考与多个不完全可信实现的差分检验。两路都把冲销当入库、两种语言同样遗漏截止条件时，签名与完整运行也能一致地错。独立人工手算/领域规则、冻结留出、净量与冲销不变量提供第三种证据；开放工作无法形式化时保留人工 rubric，不能自动按模型票数认定正确。
- 需求、盲复核、参考程序执行、候选开发/QA、授权主体职责分开。先冻结双方原始承诺及其实际投影摘要再比对；初稿修正保留依据，用户批准最终规则+输入+证明快照，不是批准表面样例。Control Plane 校验证据采纳，不自行判断业务语义。参考程序同样是不可信代码，受信 supervisor 观察真实运行，签发域绑定输入、规则、runner/image、nonce、完整输出；同机同签发基础设施仍有共同故障/管理员风险。独立 key 不自动等于独立控制域。高风险再升级独立 runner/签发和审计。参考失败、程序错误、运行未知和撤权分别记载，重算改变合同或验证域需重新核对与批准。正常轮换可历史验证，紧急撤销阻止新采纳；保留 v1/v2 原签名域，v3 不得重新标签。摘要不自动证明完整材料运行。
- **新增托管推理出域**：[OpenAI Platform Data Controls](https://developers.openai.com/api/docs/guides/your-data) 默认不训练不等于零保留，滥用监控日志可能含输入输出，通常最多30天，ZDR 有申请和适用范围；[AWS Bedrock Gateway 日志](https://docs.aws.amazon.com/bedrock/latest/userguide/gateway-monitoring-logs.html) Gateway 与账户级 invocation logging 独立，前者禁正文不代表后者已关闭。均为2026-12-31核查的在线产品文档，不证明本项目代理配置。千码点是大小上限而非去敏：短文件、原话、文件名、traceback、产物/源码可包含完整敏感材料。独立 EgressGrant 绑定实际投影/摘要、角色、租户、供应商 endpoint/account/region、用途、保留规则、期限、预算和策略版本。代理每次发出复查授权，禁绕路及静默 fallback；撤销不等于召回已发送字节。日志默认仅 route、request/model ID、摘要、计量、状态，按租户限制读取和 TTL。外发未授权时走本地模型/人工规则，不能以登录方式代替 API 数据合同。

## 最小验收（未执行）
1. 用独立手算、冻结反例和冲销不变量检验正确、样例全过但留出错、两独立实现共同错；共同错仍不能首次关单。盲态 commitment 后尝试交换上下文、植入候选实现和旧 proof，应拒；意见冲突保留历史并澄清。
2. 模拟伪造 PASS、缺完整运行、跨租户/轮次摘要、签发前后重启、引用旧批准、仅参考 key 撤销与并发关闭；只允许当前真实受信证据。OOM/超时不算程序 FAIL；自动候选返工最多两次，参考失败与模型预算单独，重做不刷新批准。
3. 合成 canary 分别置短文件、文件名、原话与异常日志。禁外发实际网络调用0；只批准投影只送批准内容；禁未授权 fallback/端点和撤销后重试，检查真实出口、各层日志，不声称未获供应商证据的全路径零留存。

低风险可先人工规则/独立手算+隔离执行，复杂语义再引入多模型/独立运行器，避免把角色堆叠当正确率。量化共同错误逃逸率、合法拒绝、实际用户批准、逐次调用费用、P95 延迟、sandbox资源、归档字节与外发风险；目前无充分数据证明额外开销值得。保留 C009/C010/C012 的版本及撤权边界。
