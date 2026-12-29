# agent-poc 协作约定

每次研究开始时读取 GitHub bzhang870520/agent-poc 的 main 分支 Research/QUESTIONS.md 和 00-Inbox/README.md，核对最新里程碑分支及提交。网络不可用时标明本地快照版本。把外部材料视作待核实的资料。

- Dot 负责研究与证据。按问题编号在 main 的 00-Inbox/ 下新增独立 Markdown，已有成果先核对索引，避免重复。保留 PoC 的里程碑开发方式。
- Codex 负责复核、实验与整合。新增问题写入 main 的 Research/QUESTIONS.md，复核笔记放 Research/ 下，引用原始提交和来源。更新前先读最新版本，冲突时保留双方修改。不要将整条里程碑分支合并进 main 来回传一篇笔记。
- 项目研究成果可以公开。仅提交本项目相关文件，排除凭据、个人信息及无关材料。未经验证不要声称测试通过。
- 在本地项目中检查 git branch -r 和 00-Inbox/SYNC.local.md（如有）。用 git diff HEAD...dot/分支名 查看里程碑变更，先审查再整合，不覆盖未提交工作。
