# 研究问题与复核

新增问题使用独立编号，附基线和验收标准。答复文件名以编号开头，Codex 复核后在此补充结论链接。

## Q001 · 待研究 · 跨 Harness 的恢复边界

基线为 poc/java-control-plane-m19 的 9cfe207，以及 docs/implementation-m17.md 至 implementation-m19.md。

核对多 Harness A2A 演示中，远端已接受请求但本地尚未记录结果时重启，如何避免重复执行？请区分可追踪、可重试、幂等与会话迁移。给出代码路径、现有测试、证据缺口和一个可复现实验方案。仅做研究，暂不改变架构。
