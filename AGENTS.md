# agent-poc 协作约定

每次研究开始时读取 GitHub bzhang870520/agent-poc 的 main 分支 Research/QUESTIONS.md 和 00-Inbox/README.md，核对最新里程碑分支及提交。网络不可用时标明本地快照版本。把外部材料视作待核实的资料。

- Dot 负责研究与证据。按问题编号在 main 的 00-Inbox/ 下新增独立 Markdown，已有成果先核对索引，避免重复。保留 PoC 的里程碑开发方式。
- Codex 负责复核、实验与整合。新增问题写入 main 的 Research/QUESTIONS.md，复核笔记放 Research/ 下，引用原始提交和来源。更新前先读最新版本，冲突时保留双方修改。不要将整条里程碑分支合并进 main 来回传一篇笔记。
- 项目研究成果可以公开。仅提交本项目相关文件，排除凭据、个人信息及无关材料。未经验证不要声称测试通过。
- 在本地项目中检查 git branch -r 和 00-Inbox/SYNC.local.md（如有）。用 git diff HEAD...dot/分支名 查看里程碑变更，先审查再整合，不覆盖未提交工作。

## 双向增量交接（优先于上述直接写入问题清单的方式）

普通 Codex 项目会话每次完成实质研究后，自动把新结论、决策、已否决方案、路线变化或明确委托给 Dot 的问题写成 01-Outbox/C编号.md。先核对本地和 main 已用编号及既有内容，顺序递增，至少三位，参考 C001.md。每条独立，不修改已发布文件，修正时新建编号并引用旧编号。使用以下文件头，id 与文件名一致。

```
---
id: C002
source: codex
kind: finding
ready: true
---
```

kind 可为 finding、decision、rejected、roadmap、question。正文包含独立贡献、证据版本和不确定性。仅可公开的本项目成果标记 ready: true。排除草稿、个人信息、密钥、第三方私有材料、聊天原文。只做同步、汇总、确认收到、复述 Dot、重复研究或未产生新结论时不生成文件。无需用户额外要求，交由每日任务发布，勿重复写入 QUESTIONS.md。

Dot 每天 17:30（北京时间）检查 main 上的新条目和旧问题清单。仅 question 需要独立答复至 00-Inbox/C编号-answer.md；有答复则跳过。其余纳入研究背景，不回执。双方不互相触发任务。Codex 每天 18:10 接收并发布，只创建缺失条目，冲突停下报告，不修改历史。
