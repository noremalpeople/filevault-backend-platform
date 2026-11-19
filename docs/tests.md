# 测试

在 backend 执行 `mvnw.cmd clean verify`。F0 的 MockMvc 测试检查服务健康响应。Windows 原生 MySQL 运行时，用 `scripts/smoke-test.ps1` 探测真实进程和数据源。

F0 实测 `mvnw.cmd clean verify` 共 1 项测试，失败、错误与跳过均为 0，打包成功。启动实际 JAR 后，两条健康接口均返回 UP。通过应用账号在 MySQL 8.4.13 的 `filevault_dev` 库确认 Flyway V1 成功，并在事务中插入探针用户、读取该记录及回滚后确认记录消失。授权范围核对为 `filevault_dev.*`。

F1 实测 `mvnw.cmd clean verify` 共 9 项测试，失败、错误和跳过均为 0。首次测试遇到当前沙盒的系统临时路径解析失败，将该次 JVM 的临时目录设置到可写工作区后通过。正常运行可使用 Windows 默认临时目录。

F1 另启动实际 JAR 和原生 MySQL，验证注册、重名拒绝、错误密码、会话 Cookie、CSRF、注销、持久化 BCrypt 哈希、两用户越权拒绝、文件名及内容不符拒绝、10 MiB 超限拒绝、分页、详情、下载字节及 SHA-256、重命名和软删除。确认 Flyway V1、V2 均成功。

F2 的 `mvnw.cmd clean verify` 共 11 项测试，失败、错误和跳过均为 0。原生 MySQL 配合真实 JAR 验证 14,541,840 字节 CSV 断点续传、连续两次应用启动、分片越权、错误尺寸和索引、相同内容重传、不同内容冲突、缺片、并发完成、错误 SHA-256、重复取消和到期回收。核对下载数据与原始字节相同，Flyway V3 成功。

F3 的 `mvnw.cmd clean verify` 共 13 项测试，失败、错误和跳过均为 0。真实 HTTP 和 MySQL 验证同用户跨扩展名去重、跨用户对象分离、软删除后剩余引用可下载、分享摘要与附件下载、非所有者拒绝、有效期边界、数据库仅存摘要、撤销幂等、过期与软删除失效，Flyway V4 成功。

## F4 自动化验收

- 后端 `mvnw.cmd clean verify` 执行 13 项测试并打包。
- 前端 `npm.cmd test` 执行 4 项测试，覆盖文件指纹、分片边界、缺片清单及续传缓存键。`npm.cmd run build` 执行 TypeScript 检查并生成生产静态资源。
- 启动真实应用后，在 `frontend` 执行 `npm.cmd run test:browser`。脚本通过本机 Chrome 注册、登录并上传 13 MiB CSV。暂停并刷新页面后，检查仅发送索引 1、2、3，私有下载与公开下载均逐字节比对源文件。刷新所有者页面后撤销分享，匿名接收方随后看到失效提示。最后验证重命名、软删除和退出。
- 浏览器验收使用随机生成的测试账号和合成文件，会在当前开发库保留测试记录。Chrome 使用非默认安装路径时，在本次终端设置 `FILEVAULT_CHROME`。要另存无令牌的截图，设置 `FILEVAULT_SCREENSHOTS` 为目标目录。

## F5 回归验收

在项目根目录执行以下命令。先按 README 准备运行中的原生 MySQL 和本机配置文件。

```powershell
$env:FILEVAULT_IT = 'true'
if ($env:FILEVAULT_JAVA_HOME) { $env:JAVA_HOME = $env:FILEVAULT_JAVA_HOME }
Get-Content .env.local | ForEach-Object {
    if ($_ -match '^(FILEVAULT_DB_(?:PORT|USER|PASSWORD))=(.*)$') {
        [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2], 'Process')
    }
}
Push-Location backend
.\mvnw.cmd clean verify
Pop-Location
Remove-Item Env:FILEVAULT_IT
Remove-Item Env:FILEVAULT_DB_PASSWORD
Push-Location frontend
npm.cmd ci
npm.cmd test
npm.cmd run build
Pop-Location
```

在一个终端运行 `.\scripts\start-local.ps1`，另一个终端运行：

```powershell
.\scripts\smoke-test.ps1
Push-Location frontend
npm.cmd run test:browser
Pop-Location
```

停止应用后可用 `.\scripts\start-backend.ps1 -Reconcile` 检查现有数据库与存储。集成测试使用端口自动分配的真实 Spring Boot、`filevault_dev` 和独立的临时存储目录，测试结束时清理本次生成的账号数据。不设置 `FILEVAULT_IT=true` 时，默认 Maven 验收仅运行单元测试。

F5 的后端全量验收执行 31 项测试，包含 18 项新增测试，其中 15 项连接真实 MySQL。失败、错误和跳过均为 0。测试覆盖实际静态访问、安全过滤链、Windows Junction、缺盘与同长度损坏恢复、相同及不同分片、并发完成、读取过程中的中止、后端重启、错误 SHA-256、过期及撤销、软删除、只读对账及宽限、清理重试、配额及回滚补偿。集成测试的对象和上传会话预留上限分别配置为 12 MiB，以较小样例验证边界。

前端 6 项测试通过，新增分片补传和失败会话显式重启用例。生产构建、真实 MySQL 健康检查和 Chrome 验收通过。浏览器在保留 F4 流程的基础上，验证服务端拒绝错误整文件摘要后能通过重新开始完成真实上传。

F5 最终验收使用 Windows、Java 21 和现有原生 MySQL 8.4。通过正常启动入口验证 V5 数据库及前端页面。停止验收进程后执行独立只读对账，无引用对象、无引用分片、缺失对象、缺失开放分片、超龄暂存候选五项均为 0。故障注入测试另外验证了非零结果和宽限期。F5 未重新测量吞吐量。

## F6 回归验收

后端 36 项通过，失败、错误和跳过均为 0。新增测试验证前缀分页和权限、查询计划结果等价、缓存键隔离与提交后失效、线程池饱和、任务失败后退避和应用重启后的过期领取恢复。缓存测试中同一用户连续三次读取仅加载一次统计 SQL，用户解析仍查数据库。SQL 执行器实测见 [MySQL 查询计划](mysql-optimization.md)。

前端 6 项测试和生产构建通过。浏览器脚本同时验证账号统计和跨页前缀查询入口。

## F7 回归验收

Maven 全量 42 项通过，失败、错误和跳过均为 0。新增固定窗口边界和并发限流单测，以及真实 HTTP 的登录限流与来源校验、Range 字节与分享权限、受保护的 Actuator 读数、软删除与分享访问竞争用例。文件与分片原有回归保持通过。

前端 6 项和生产构建通过。Chrome 验收继续覆盖注册、会话、断点续传、完整下载、分享、撤销、重命名、删除及重新开始。在本机实际读取受保护指标，浏览器运行中观察到 3 次上传请求（含预期的失败）、3 次合并、2 次下载，以及 1 次完成的定时巡检。F7 另用合成数据进行传输与完整性测量，详见 [性能记录](benchmark.md)。

## F8 CI 与最终复核

[GitHub Actions](../.github/workflows/ci.yml) 配置 Windows、Java 21 和 Node.js 24。后端以 `FILEVAULT_IT=false` 执行 Maven Wrapper，19 项无需数据库的用例通过，23 项本机 MySQL 用例按此配置排除。前端按锁文件安装，执行 6 项测试及生产构建。工作流语法与对应命令已在本机验证，GitHub 托管执行另待发布后观察。

本机全量模式重新执行 42 项测试。故障注入让真实 MySQL 拒绝违反 CHECK 约束的写入，并断言新对象和逻辑记录随回滚撤销。对账测试也确认应用内巡检排除仍活跃的超龄暂存文件。

## AI 集成验收

Windows 本机 Maven Wrapper `clean verify` 通过 42 项，失败、错误或跳过均为 0，包含真实 MySQL。Vitest 6 项和 Vue 生产构建通过。真实 Chrome 分别执行原有文件流程和 AI 工作区脚本。后者使用合成文件验证索引、PDF 真实页引用、比较、多轮刷新恢复和删除后拒绝。由 Java 调用 Python 的 API 场景另验证四种上传格式、跨账号文件/任务/检索权限、重复索引和服务离线错误。

DocPilot 使用真实 CPU 模型运行 Ruff 和 pytest（21 项）。MCP 既使用专用 HTTP 测试服务测试 stdio 协议，也用合成用户的真实 Java Session 验证完整检索路径。外部 LLM 协议和错误用测试替身，不计为真实供应商验收。详见 [Windows 与 AI 集成](ai-integration.md)。

`scripts/start-filevault-ai.ps1 -SkipBuild -VerifyRestart` 验证无文本 PDF 的永久失败、同版本幂等与显式重建、跨账号拒绝读取会话及 Java 完整进程重启。重新登录后从真实 MySQL 读取已完成任务，证据逐项一致，重启前的待处理任务也能继续完成。独立 Python 重启测试在两个 Uvicorn 进程间复用同一临时数据目录，验证检索和一轮历史恢复。

## A9 最终回归

| 实际命令或验证入口 | 结果 |
|---|---|
| 后端 `FILEVAULT_IT=true` 与 Maven Wrapper `clean verify`，复用本机离线缓存 | MySQL 8.4，42 项通过，0 失败、0 错误、0 跳过 |
| 前端 `npm.cmd test` 与 `npm.cmd run build` | 6 项通过，0 失败、0 跳过，生产构建通过 |
| DocPilot `.\.venv\Scripts\python.exe -m ruff check .` 与 `-m pytest -q` | Ruff 通过，26 项通过，0 失败、0 跳过 |
| Windows `scripts/start-filevault-ai.ps1 -SkipBuild -Smoke` | FileVault、MySQL 数据源和 DocPilot 健康状态均为 UP |
| 第二个 PowerShell 在前端执行 `npm.cmd run test:browser` 与 `node tests/ai-browser.mjs`，连接 8091 本机服务 | 两条真实 Chrome 流程通过，新增空引用拒答与带引用摘要 |
| `scripts/start-filevault-ai.ps1 -SkipBuild -VerifyRestart` | 四格式索引、MCP 工具发现与真实授权调用、跨用户拒绝、软删除后拒绝、MySQL 持久任务完成与 Java 重启恢复通过 |

Python 全量另真实重启 Uvicorn，验证 Chroma 与 SQLite 恢复，并用测试替身验证工具失败、模型超时、错误引用和重试复核。A9 外部模型配置关闭，真实生成、Token 与成本均待验收。

本次后端在 `backend` 下使用如下 Maven 参数。 `$root` 指 AI 集成仓库根目录，MySQL 配置来自忽略的本机环境。

```powershell
$env:FILEVAULT_IT = 'true'
.\mvnw.cmd -o -s "$root/.local/session-settings.xml" "-Dmaven.repo.local=$root/.local/maven-repository" "-DargLine=-Djava.io.tmpdir=$root/.local" clean verify
```

## A10–A12 最终回归

| 命令或入口 | 结果 |
|---|---|
| Maven Wrapper `clean verify`，`FILEVAULT_IT=true` | Java 42 项通过，0 失败、0 错误、0 跳过，真实 MySQL 8.4 与 8 个 Flyway 迁移 |
| `npm.cmd test`，`npm.cmd run build` | Vue 6 项通过，0 失败、0 跳过，类型检查和生产构建成功 |
| DocPilot `python -m ruff check .`，`python -m pytest -q` | Ruff 通过，32 项通过，0 失败、0 跳过，含真实 Uvicorn 重启与 Chroma 文件锁 |
| `npm.cmd run test:browser`，`node tests/ai-browser.mjs` | 真实 Chrome 文件回归和 SSE 截断后 GET 恢复通过 |
| `scripts/start-filevault-ai.ps1 -SkipBuild -VerifyRestart`，`FILEVAULT_VERIFY_FAULTS=true` | 隔离 JDBC 恢复，Java 重启与未完成任务恢复，真实 MCP 与 SSE 权限边界通过 |

故障测试环境仍连接本机真实 MySQL。驱动故障只中断测试 JVM 的独立环回代理连接。另一个环回代理暂扣 Python 的真实回答帧，软删除成功后释放，验证 Java 在正文转发前拒绝来源权限已失效的回答。 [故障细节与测量](reliability.md#a12-双服务故障验收)

## A13–A20 最终回归

本机 Java 44 项、DocPilot Python 64 项与 Vue 9 项均通过，失败及跳过均为 0。后端构建使用真实 MySQL 和 Flyway V9，Vue 通过类型检查及生产构建，Ruff 和两条系统 Chrome 流程通过。独立双进程重启测试确认 16 条事件回放顺序与单轮幂等。 [命令、环境和边界](a20-delivery.md)

## A21 回归

Windows 上执行 Maven Wrapper `clean verify`，真实 MySQL 模式通过 44 项，失败、错误、跳过均为 0。前端 `npm.cmd test` 通过 9 项，`npm.cmd run build` 通过。DocPilot 执行 Ruff 和 pytest，69 项通过，失败与跳过均为 0。

启动本机 Java 与 DocPilot 后，使用系统 Chrome 执行 `npm.cmd run test:browser` 和 `node tests/ai-browser.mjs`，文件工作区与 AI 工作区均通过。新增实测一问中查英、一问英查中，两轮均通过真实 SSE 返回对应文件和原文。 [浏览器测试](../frontend/tests/ai-browser.mjs)

`scripts/start-filevault-ai.ps1 -SkipBuild -VerifyInFlight` 分别强制终止处于运行状态的 Java 和 Python。实测 Java 从第 8 条事件续接，Python 重启后能从已保存的检查点显式恢复，均保留唯一完成轮次。 [执行中崩溃与恢复](a21-in-flight.md)

## A22 回归

本机 Maven `clean verify` 使用真实 MySQL，44 项通过，失败、错误和跳过均为 0。DocPilot Ruff 和 pytest 通过，71 项无跳过。Vue 测试 9 项通过，生产构建成功。

`scripts/start-filevault-ai.ps1 -SkipBuild -VerifyCheckpointWindows` 验证 SQLite 首写前同 ID 重送无工具运行、已提交后双进程崩溃复原两轮，以及恢复后未调用 `Agent.run`。 [故障边界、权限和原始结果](a22-checkpoint-windows.md)

两个崩溃窗口复跑的原始结果一致。既有 `-VerifyInFlight` 继续通过。系统 Chrome 真实运行了文件管理与 AI 工作区两条流程，包含双向问答、原文引用和流回放。

## 索引单实例部署回归

使用与日常开发库分开的本机 MySQL 测试实例。`filevault_dev` 用于原有集成测试，另准备专用 `filevault_ai_it` 用于部署守卫测试。两库均给测试应用账号数据库内的 `SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES` 权限，连接账号与密码通过环境变量提供。`filevault_ai_it` 的部署绑定表在开始前应为空。用例只创建及清理测试账号下的合成元数据，文件目录由 JUnit 分配。

```powershell
# 本机隔离 MySQL 的端口、账号、密码通过 FILEVAULT_DB_PORT、FILEVAULT_DB_USER、FILEVAULT_DB_PASSWORD 提供
$env:FILEVAULT_IT = 'true'
Push-Location backend
.\mvnw.cmd clean verify
Pop-Location
```

`AiDeploymentMysqlTest` 覆盖锁持有者领取和幂等完成、第二实例竞争、真实第二个 Web 应用使用不同目录被拒绝、同一目录重启后仅按过期租约接管、失败退避、以及锁连接被 MySQL 终止后旧 Worker 无法恢复到其他实例占用的库。缺少独立测试库时全量用例会失败。 [测试源码](../backend/src/test/java/com/filevault/ai/AiDeploymentMysqlTest.java) · [启动方式](ai-single-instance.md)

最终回归使用 Windows、Java 21 与隔离 MySQL 8.4。原 AI 构建先迁移到 V9，本轮 `clean verify` 后查到 10 个执行成功的版本化迁移。后端 50 项通过（含新增 6 项），DocPilot Ruff 及 pytest 71 项通过，Vue 9 项和生产构建通过，失败与跳过均为 0。两条系统 Chrome 流程通过。在相同 MySQL 库、不同私有目录条件下启动第二个真实 Java 进程，进程以 `FILEVAULT_AI_DB_IN_USE` 退出，首个进程继续正常索引与服务浏览器。

在同一套隔离数据上串行运行 `-VerifyRestart`（`FILEVAULT_VERIFY_FAULTS=true`）、`-VerifyJournal`、`-VerifyInFlight` 和 `-VerifyCheckpointWindows`。实测真实 MCP 授权调用及跨用户拒绝、JDBC 中断恢复、四种文件索引、软删除后失效、流断线回放、Java/Python 重启和两个 SQLite 写入边界。SSE 恢复保留已完成轮次，未重复执行。 [恢复行为与范围](a22-checkpoint-windows.md)
