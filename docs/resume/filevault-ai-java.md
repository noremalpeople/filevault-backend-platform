# FileVault · Java 后端实习描述

- 使用 Java 21、Spring Boot、Spring Security、MyBatis 和 MySQL 开发文件管理平台，支持分片上传、断点续传、SHA-256 完整性校验、幂等重试和并发完成保护。
- 使用 Caffeine 缓存文件统计，结合 SQL 索引与执行计划记录优化查询。实现 MySQL 后台任务租约与条件更新、存储对账和失败恢复。
- 实现 Java 与 FastAPI 回环集成，按 Session、当前文件所有权和 SHA-256 版本限制私有检索。通过真实 MySQL 验证 Java 重启后待处理索引继续执行，并通过用户 Session 验证 MCP 只读检索。
- 在 Windows 上运行 42 项后端测试（含真实 MySQL）、6 项 Vue 测试，并完成真实 Chrome 文件与本地问答回归。 [测试记录](../tests.md)

验收范围包括本地 RAG、代码定义的 LangGraph 流程和真实 MCP。外部 LLM 与公网部署待验证。 [架构](../ai-integration.md)
