# FileVault DocPilot · AI 应用开发实习描述

- 用 FastAPI、PyMuPDF、量化多语 E5 与 Chroma 构建本地文档检索，支持 PDF、TXT、Markdown、CSV 解析与页码或行号引用。
- 用 LangGraph 实现固定的检索、引用复读、问答证据筛查、摘要摘录和双文档比较流程。以 SQLite checkpoint 恢复多轮状态、引用工具失败和中断执行。
- 通过 Java 文件授权、向量 owner/内容版本过滤、引用回读和返回前复核控制私有知识库边界，以 MCP stdio 暴露受当前 Session 约束的只读检索。
- 建立独立开发集和留出集，比较句段证据筛查前后的 Recall@K、正确拒答与误拒率，分析跨语种和近义干扰。 [集成验收](../ai-integration.md)

本地 RAG、固定工具流程和 MCP 已验证。真实外部 LLM 的回答质量、自主工具规划和成本待验证。筛查指标仅适用于合成语料。
