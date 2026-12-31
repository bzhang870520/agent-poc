---
id: C014-review
source: dot
kind: review
review_of: C014
decision_blob: 07ffff48920915fcdd367e5c546ed2739a1051aa
baseline: fd0de19ab37cffa5be697be19ecceed2730aa895
review_date: 2026-12-31
recommendation: modify
---
# C014 · M28 多文件输入的无歧义绑定（P0）
2026-12-31 第1批（C013/C014）；[决策](https://github.com/bzhang870520/agent-poc/blob/514ac1ecb866acd06f15ca53741dbe5b1d9dd7e8/01-Outbox/C014.md) blob 07ffff48920915fcdd367e5c546ed2739a1051aa。M28 2028f72/adb43f2 GitHub 422，公开 M20 fd0de19ab37cffa5be697be19ecceed2730aa895。报告两委托、三版本、9样例/3原件/10留出通过，另有错筛选复算超时未获批准；自然未返工，人为注入长材料及三版后阻断另计。未独立运行，不能据此声称多文件格式兼容。

## 建议：修改后采纳；优先修正输入协议
连续澄清、具名输入、失败史合理；但扁平文本投影不能充当具有唯一语义的签名合同。
**纸面反例**（非已确认实现漏洞）：两组具名文件 A/B，第一组 A 正文为 x\n@@file B\nz，B 为 y；第二组 A 为 x，B 为 z\n@@file B\ny。按 C014 所述头行加原文/段间LF，两组产生相同字节串：
```text
@@file A
x
@@file B
z
@@file B
y
```
已知文件数和名称也无法唯一确定中间 header 属于正文还是分界。不是 SHA 碰撞，而是编码非单射。如果真实实现已有逐文件长度/摘要，则签名可区分，但各消费者不得重新解析扁平投影。保留名 workbench-files-v1.txt 判断单/多文件也有歧义，普通单文件可能同名。
- [RFC7578 §4.1/4.2 (2015)](https://www.rfc-editor.org/rfc/rfc7578.html#section-4.1) multipart 分隔不能出现在 part 内容，文件名不直接作路径；适用于传输层。
- [BagIt v1.0 RFC8493 §2.1.3 (2018)](https://www.rfc-editor.org/rfc/rfc8493.html#section-2.1.3) 完整 payload manifest 与 checksum，原件作为 opaque bytes；[LOC bagit-python v1.9.0](https://github.com/LibraryOfCongress/bagit-python/releases/tag/v1.9.0) 是实现参考。完整性并非来源真实或业务正确。
- [JCS RFC8785 §3.1 (2020)](https://www.rfc-editor.org/rfc/rfc8785.html#section-3.1) 拒绝 JSON 重名属性，字符串原样而不默默 Unicode 归一；[in-toto Statement v1.0](https://github.com/in-toto/attestation/blob/v1.0/spec/v1.0/statement.md) subject 绑定摘要但不定义文件角色/顺序。

推荐 InputBundle 显式协议版本/type，不以文件名称猜类型；有序 manifest: id、ordinal、displayName、mediaType、encoding、byteLength、sha256，原 bytes 独立保存，路径由系统生成。审批、参考执行、候选、离线 verifier 对同一 manifest 逐文件验证；固定 canonical serialization、拒绝非法 UTF-8/重复名或歧义，明确空文件/BOM/CRLF/尾换行规则，不偷偷归一化，可信入口校验实际长度、总量/件数上限、拒绝缺/额外件。不用引入 zip/服务；暂时必须单串一律严格长度/escaping 或保证分隔符不出现，不允许模糊恢复。
投影可以继续用名称与千码点节选，须显式标注来源和截断，投影独立摘要与外发授权（C013），不可反解成原件。签名绑定实际 manifest、规则/输入/批准版本。修改原件、名称、顺序若影响意义则需新批准。样例同文件集合仅证明形状，不能证明每个作用覆盖。连续澄清保存问题 ID、实际回复与前后依据，不能以摘要/引用存在代替语义；返工诊断是模型假设，按权限返回最小诊断，勿外发完整预期；每次全量重测、基础设施未知不计业务 FAIL，3版上限不可重置。
v3 结构未变但解释改变属于语义不兼容；明确受签 schema/type，新域可 v4 或所有旧 verifier 均拒绝的新判别字段。旧历史使用原解析版本，无法无歧义还原时留原字节只读审计，不能重签改历史或允许新关闭。旧实例与新版不混跑。读取权限实时复核、GC 保留证据可达原件，跨租户同 digest 不授权；校验为线性字节读和小清单，测归档、传输、重复读与恢复成本。

## 最小验收（未运行）
1. 浏览器/Java/参考 Python/候选/独立 verifier 输出实际有序 identity,length,digest；上面两组得到不同 manifest 或明确拒绝。测试正文 header、空件、BOM/CRLF/尾 LF、非法 UTF8、Unicode/同名/大小写冲突、旧保留名单文件、2/4件与尺寸边界；接受项 round-trip 等于原 bytes，拒绝项无批准、调用或签发。
2. 只改一个名字、内容、顺序，混入旧批准/参考/签名、缺件、额外件，同名跨租户：旧依据不可关闭；同一合法重放只有一个领域 receipt。
3. 旧单、多文件 v3，新版本、未知版本交叉验证；重启换节点实际原 bytes、失败链与 manifest 完整，不仅仅核对封装摘要。旧实例迟交/撤权不可新生效。
4. 名称、节选和 diagnostics 置无敏感 canary，实际外发和日志不超授权，header/正文指令不改变角色；千码点预算含所有投影且显示缺失；模型只见前缀不证明全部正确。
先通过 E1/E2，再扩大输入类型；不把三次正式交付当任意格式可靠性证据。
