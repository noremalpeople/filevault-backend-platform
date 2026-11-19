# FileVault · Java 后端实习描述

- 使用 Java 21、Spring Boot、Spring Security、MyBatis 和 MySQL 开发文件管理平台，支持分片上传、断点续传、SHA-256 完整性校验、幂等重试和并发完成保护。
- 使用 Caffeine 缓存文件统计，结合 SQL 索引与执行计划记录优化查询。实现 MySQL 后台任务租约与条件更新、存储对账和失败恢复。
- 实现 Java 与 FastAPI 回环集成，以当前登录会话和文件所有权签发授权范围，并通过内容版本校验、常量时间服务认证、请求限流和外部生成前复核保护私有文档。
- 在 Windows 上运行 42 项后端测试（含真实 MySQL）、6 项 Vue 测试，并完成真实 Chrome 文件与 AI 工作区回归。 [测试记录](../tests.md)
