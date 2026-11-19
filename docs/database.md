# Windows 原生 MySQL

在独立的 MySQL 8.4 实例中用管理员客户端交互执行，密码占位符应换成你的随机强密码。

```sql
CREATE DATABASE filevault_dev CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER 'filevault_app'@'localhost' IDENTIFIED BY '<generated-password>';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES
    ON filevault_dev.* TO 'filevault_app'@'localhost';
```

开发账号的 DDL 权限用于 Flyway 迁移，作用域仅为 `filevault_dev.*`。启动时执行 `V1__users.sql` 与后续增量迁移，Flyway 的 clean 功能关闭。用 `SELECT DATABASE(), CURRENT_USER();` 和 `SHOW GRANTS FOR CURRENT_USER;` 检查实际连接及权限。

`V2__files.sql` 增加 `file_objects` 和 `user_files`。复合外键确保文件及其物理对象属于同一用户。列表按所有者、软删除状态、创建时间和 ID 排序。

`V3__uploads.sql` 增加 `upload_sessions` 和 `upload_chunks`。分片复合主键限制会话内的索引唯一性。请求通过所有者与 ID 锁定会话行，完整文件登记和会话完成在同一事务内写入。

`V4__sharing.sql` 为文件记录补齐逻辑 MIME 类型并新增 `share_links`。复合外键关联分享与同一所有者的文件，唯一索引定位令牌摘要。对象按所有者、已验证 SHA-256 和体积查重，文件逻辑记录可保留各自的文件名和 MIME 类型。

`V5__upload_recovery.sql` 为不可继续的验证失败增加 `FAILED` 状态，为分片清理增加下次尝试时间。默认端口为 3308，便携 MySQL 数据目录建议使用本机可写的纯 ASCII 路径。若应用无法连接，先运行 `.\scripts\check-env.ps1` 确认端口，再核对 MySQL 回环绑定与应用账号权限。

`V6__file_search_and_maintenance.sql` 增加文件名前缀索引和巡检任务表。巡检表持久化去重窗口、状态、可领取时间、租约、重试次数及脱敏结果。[查询计划](mysql-optimization.md) · [巡检约定](reliability.md)

AI 分支的 V7 新增索引任务与会话范围，V8 新增会话标题，V9 新增 `ai_stream_runs` 与 `ai_stream_events`。V9 将所有者、会话与运行 ID 作为复合主键，事件按序号回放，通过含所有者的复合外键关联到对应运行。Java 另校验运行与会话的所有权。MySQL 日志保存元数据，原文与问答保留在 DocPilot 的 SQLite 检查点。 [V9 迁移](../backend/src/main/resources/db/migration/V9__ai_stream_journal.sql) · [恢复协议](a17-journal.md)

V10 增加 `ai_storage_binding`，由首个成功启动的 AI 进程写入当前私有存储标识。历史索引任务继续使用已有状态、租约和领取令牌。领取和完成 SQL 另验证连接持有 MySQL 库级排他锁。 [V10 迁移](../backend/src/main/resources/db/migration/V10__ai_storage_binding.sql) · [部署绑定](ai-single-instance.md)
