# FileVault AI 单实例部署与索引队列

## 问题来源与修复

旧版定时调度器中的 `AtomicBoolean` 只串行化本 JVM 的轮询。MySQL 按状态全库选择到期的 `PENDING` 任务和租约过期的 `RUNNING` 任务。领取令牌区分同一任务的各次尝试。用户 ID、文件 ID、SHA-256 和令牌都无法说明某个 Java 进程能否读取磁盘对象。领取后，Java 在本进程的 `LocalStorage` 中用对象键打开文件，再将字节发送到本机 DocPilot。两个实例共用同一 MySQL 库、使用不同私有目录时，错误实例也会领取并消耗重试次数。DocPilot 校验收到的字节散列及 owner/version，无法替 Java 找到另一台或另一目录中的磁盘对象。

现在一个 MySQL 库同一时刻只允许一个启用 AI 的 FileVault 进程。Java 在启动时用专用的非连接池 JDBC 会话争用由当前库名派生的 MySQL 排他锁。Worker 用持有锁的同一会话执行查询和更新，MySQL 在任务 SQL 内再次检查 `CONNECTION_ID()` 是否仍持有锁。会话断开后当前批次的剩余 SQL 停止，下一批才重新争用。180 秒任务租约、最多 3 次尝试、失败退避、完成令牌和 Python 文件版本幂等保持原语义。 [启动守卫](../backend/src/main/java/com/filevault/ai/AiDeployment.java) · [任务 SQL](../backend/src/main/java/com/filevault/ai/AiRepository.java) · [文件和 Python 调用](../backend/src/main/java/com/filevault/ai/AiIndexer.java)

Flyway V10 只新增 `ai_storage_binding`，用一行记录该库配对的私有存储 UUID。首次以 AI 启动时，Java 在规范化的实际存储根创建或验证普通文件 `.filevault-ai-storage-id`，再登记绑定。这是部署身份而不是凭据。后续同一目录重启沿用身份。缺少标识、标识不匹配或文件格式不合法会拒绝启动。V10 不更新历史文件、会话或队列记录。 [增量迁移](../backend/src/main/resources/db/migration/V10__ai_storage_binding.sql)

## Windows 启动与限制

1. 使用同一套既有 MySQL 库、私有文件目录和 DocPilot 数据目录。首次升级时，先停止连接该库的旧 FileVault 进程，再用实际存放文件的目录启动一次 AI 版。原有数据库升级后的第一份配对由这次启动确立。
2. 在忽略的 `.env.local` 配置 `FILEVAULT_DB_PORT`、账号、密码、`FILEVAULT_STORAGE_ROOT` 和随机 `FILEVAULT_AI_KEY`。持久使用同一文件目录和同一 DocPilot SQLite/Chroma 数据。重新迁移或恢复时，以配套的数据库与完整目录为单位保留根目录标识。
3. 在 FileVault AI 仓库根目录运行下列脚本。已构建时可加 `-SkipBuild -Smoke` 检查运行。 [环境准备和回环接口](ai-integration.md)

```powershell
.\scripts\start-filevault-ai.ps1
```

| 启动错误 | 含义 |
|---|---|
| `FILEVAULT_AI_DB_IN_USE` | 该 MySQL 库已经有一个 AI 进程持有排他锁。请核对并使用该进程，或先正常退出它再重启 |
| `FILEVAULT_AI_STORAGE_MISMATCH` | 当前私有目录与已经登记的库配对不同，或找不到原有标识。确认并恢复正确的目录 |
| `FILEVAULT_AI_STORAGE_MARKER_INVALID` | 标识不是符合格式的普通 UUID 文件。以配套备份或既有正确目录恢复 |
| `FILEVAULT_AI_GUARD_UNAVAILABLE` | 无法建立 JDBC 会话或读取/写入本机存储标识。查看 Java 启动日志 |

这是本机单实例部署约定。独立部署应分别使用不同的数据库、本地文件目录、DocPilot 数据及端口。同一库两套私有存储、旧版 Worker 混跑、后端共享库的多实例、MySQL 主从切换和多进程共享 DocPilot SQLite/Chroma 均未作为部署模式验收。禁用 AI 的进程不启动索引 Worker，部署约定仍要求相同文件库配套使用其私有存储。 [集成验证](tests.md#索引单实例部署回归)
