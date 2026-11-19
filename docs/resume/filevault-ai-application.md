# FileVault DocPilot · AI 应用开发实习描述

- 用 FastAPI、PyMuPDF、量化多语 E5 与 Chroma 构建本地文档检索，支持 PDF、TXT、Markdown、CSV 解析与页码或行号引用。
- 用 LangGraph 实现语义检索、片段抽取和跨文档分析流程，以 SQLite checkpoint 持久化多轮会话并恢复中断执行。
- 通过 Java 文件授权、向量 owner/内容版本过滤、引用回读和返回前复核控制私有知识库边界，以 MCP stdio 暴露受当前 Session 约束的只读检索。
- 构建 21 题合成评测和两套分块实验，记录 Recall@K、引用位置完整性和延迟，识别阈值在无答案问题上的误召回。 [集成验收](../ai-integration.md)
