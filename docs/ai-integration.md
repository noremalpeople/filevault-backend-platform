# FileVault 与 DocPilot

FileVault 作为身份和文件授权入口。用户 AI API 由 Spring Security 保护，Vue 不直接调用 Python。本机 DocPilot 提供 CPU 文档解析、向量检索、持久化 Agent 与 stdio MCP。

```mermaid
flowchart LR
    UI[Vue 3] -->|Session 与 CSRF| API[Spring Boot]
    API --> Store[(私有文件)]
    API --> Mysql[(MySQL 任务与会话范围)]
    API -->|回环服务密钥与授权范围| Doc[DocPilot]
    Doc -->|外部生成前复核当前文件权限| API
    Doc --> C[(Chroma)]
    Doc --> S[(SQLite)]
```

先按 FileVault README 初始化 `filevault_dev`。将 DocPilot 放在同级目录，在它的根目录创建 Python 3.12 的 `.venv` 并安装 `requirements.lock`，运行 `scripts/install-model.ps1`。在 FileVault 忽略的 `.env.local` 设置至少 32 字符的随机 `FILEVAULT_AI_KEY` 和专用端口，执行 `scripts/start-filevault-ai.ps1`。已构建的项目可用 `-SkipBuild -Smoke` 验证两个健康接口。按 Ctrl+C 退出监督脚本。

重启或升级时继续使用同一套数据库、私有文件目录和 DocPilot 数据。AI 启动在 MySQL 获得独占运行权，并核对与私有目录的持久配对。 [Windows 单实例与启动故障](ai-single-instance.md)

- [安全边界](#安全边界) · [后端 API](api.md) · [验收记录](tests.md) · [面试手册](interview/filevault-ai-interview-guide.md)
- [Java 后端简历版](resume/filevault-ai-java.md) · [AI 应用开发简历版](resume/filevault-ai-application.md)

## 安全边界

Java 从所有者活跃文件校验 ID 与 SHA 范围，回环 Python 再过滤 owner 和版本。软删除后先阻断 Java 访问，后台再清理失效向量。旧会话包含失效范围时，隐藏整份历史。公开分享仅授予现有文件分享接口定义的权限。

外部模型默认关闭。启用后仍需请求明确同意，并在发送之前再次询问 Java。外部提供方可能保存用户问题与检索片段。Chrome 实测为本地检索模式。真实外部 LLM 生成与 Token 流待验证。 [当前 SSE 回放与协作取消](a17-journal.md)

## 验收和截图

Chrome 使用合成账号和文件验证索引、问答、真实引用、比较、会话刷新恢复与软删除拒绝。原文件浏览器回归全部通过。[文件工作区](ai-screenshots/01-files.png) · [索引](ai-screenshots/02-indexed.png) · [带引用问答](ai-screenshots/03-question.png) · [对比](ai-screenshots/04-compare.png)

本地运行 `scripts/start-filevault-ai.ps1 -SkipBuild -VerifyRestart` 会以合成账户和文件验证四种格式、索引与权限、无文本 PDF 报错及 Java 进程重启后 MySQL 任务和检索证据的恢复。独立 DocPilot 测试还实际重启 Uvicorn，证明 Chroma 和 SQLite 各自恢复。测试账号记录保留在开发库，仍适用原文件软删除机制。

文件所有者可以从界面显式重建已完成的索引，例如更换分块配置后。它复用原任务 ID。Chroma 用当前索引版本选择 collection 和分块 ID。旧配置的历史 collection 需要单独管理。

A9 将本地搜索候选和开放式问答的证据分开。LangGraph 回读实际引用后用局部 E5 与词面信号筛查，证据不足时界面显示拒答且无来源列表。对 24 题独立合成留出集，正确拒答由 0/11 增到 2/11，误拒由 0/13 增到 1/13，Recall@5 保持 92.31%。软删除和跨用户限制沿用现有权限校验。完整数据在独立 DocPilot 仓库的 `docs/evaluation.md` 和 `evaluation/a9-test-results.json`。 [A9 执行结果](tests.md#a9-最终回归)

双进程持久化重启验证使用 `.\scripts\start-filevault-ai.ps1 -SkipBuild -VerifyJournal`，它使用合成文件和独立临时 DocPilot 数据。`RUN_INTERRUPTED` 时先刷新会话，再在界面显示待恢复任务时使用显式恢复。`STREAM_EXPIRED` 时可尝试读取已完成历史。 [最新验收](tests.md#索引单实例部署回归) · [RAG 已知限制](rag-a22-limitations.md)
