# FileVault AI A13–A20 本机交付记录

Java AI 分支由 `0846c84` 开始，DocPilot 由 `72b29ee` 开始。原稳定仓库 main 和 v1.0.0 指向 `748eb9c`，原有暂存改动保留。仓库各自在本地提交。

## 阶段、实现与验收范围

| 阶段 | 实际交付 |
|---|---|
| A13 | 核对三个工作区、运行环境与原回归。证据归一化、SSE 游标、索引版本确认分别随 A14、A17、A19 修复 |
| A14 | 证据筛查按原文属性、适用条件、版本和语义相关性比较，支持部分简单单位换算、日期及肯否冲突。引用需回读 |
| A15 | DocPilot 保留旧数据，新建 16 道开发题与 64 道冻结题。基线和新策略使用同一语料及标签 |
| A16 | 确定性 LangGraph 的工具注册、任务和结果限额，外部模型适配器的授权、错误、期限和引用检查。真实模型关闭，MCP stdio 走真实 Java Session |
| A17 | Flyway V9 新增 MySQL 任务与事件表，事务确定唯一终态。双服务重启后按事件 ID 回放，同一任务只保留一轮 |
| A18 | 原文搜索、引用下载前复查授权及 SHA-256、SSE 局部断线恢复、刷新恢复、来源失效提示和模型状态提示 |
| A19 | Java 确认引用位置与分块 ID、提交索引结果前再次校验当前文件版本。真实 MySQL 隔离故障与恢复、真实 Chroma 文件锁、受控 SQLite 失败和缺模型文件 |
| A20 | 后端、Python、Vue、真实 Chrome、原生 Windows 健康与双服务回归，附冻结集和本机规模测量 |

## 实际命令与结果

| 仓库及入口 | 结果 |
|---|---|
| FileVault AI 后端，`FILEVAULT_IT=true`，Maven Wrapper `clean verify` | 44 项通过，0 失败、0 错误、0 跳过，打包成功。2 项日志测试和原集成测试使用真实 MySQL |
| DocPilot，`python -m ruff check .`、`python -m pytest -q --basetemp .local/a20-end-verification` | Ruff 通过；64 项通过，0 失败、0 跳过 |
| FileVault AI 前端，`npm.cmd test`、`npm.cmd run build` | 9 项通过，0 失败、0 跳过；Vue 类型检查与生产构建通过 |
| 模型关闭，Native Windows `scripts/start-filevault-ai.ps1 -SkipBuild -VerifyJournal` | Java、Python 与实际 MySQL 就绪。两个同 ID 订阅收到相同的 16 条编号事件。两个进程重启后从游标 1 重放两次完全一致，只有一轮；跨用户及文件软删除后回放拒绝 |
| Native Windows `scripts/start-filevault-ai.ps1 -SkipBuild -VerifyRestart`，`FILEVAULT_VERIFY_FAULTS=true` | 隔离 JDBC 回环中断返回 503，恢复后真实 MySQL 健康。原 Java 重启前的待处理索引恢复。PDF、Markdown、TXT、CSV 索引、重复提交、跨用户、MCP、SSE 并发软删除通过 |
| 运行双服务后，在前端执行 `npm.cmd run test:browser`、`node tests/ai-browser.mjs` | 两条 Chrome 流程通过。覆盖文件上传、刷新续传、完整下载、分享和撤销。AI 覆盖真实搜索、索引、下载引用、问答和追问、SSE 截断后的 GET、待回放时刷新、拒答、摘要、对比及软删除 |

Maven 使用已有依赖缓存，实际命令见[测试文档](tests.md#a9-最终回归)中的离线模式。浏览器使用系统 Chrome，Node 24.19.0。运行浏览器时可在第一个 PowerShell 使用以下启动命令，已构建时加 `-SkipBuild`。第二窗口设置 `FILEVAULT_BROWSER_URL` 为启动时实际输出的本机地址，再从 `frontend` 运行表中的两条脚本。服务日志由启动器写到本机忽略的 `.local/start-*`。 [准备 MySQL、模型与本机配置](ai-integration.md)

```powershell
.\scripts\start-filevault-ai.ps1
```

## 一致性、权限与观察

Java 在搜索、历史、回放及转发回答前确认原文件归属、当前 SHA-256 和软删除状态。DocPilot 将同一范围用于 Chroma owner/version 过滤与 SQLite 会话绑定。V9 只保存事件元数据，读取正文时重新走 Java 当前授权和 Python 已完成轮次查询。浏览器按事件 ID 去重，用 Session 所属的游标恢复。对运行中的答案做真实回环拦截，删除文件成功后释放回答帧，Java 拒绝转发正文。测试还覆盖缺失或错误 CSRF、错误内部密钥、另一账号的文件与会话、MCP 调用和 Checkpoint 归属。Python 的合成注入文档用于验证确定性工具的授权约束，外部模型替身用于验证模型不能扩大工具权限。

指标包括 Java 到 DocPilot 搜索计时、索引结果和 SSE 状态计数，DocPilot 结构化日志记录工具和模型适配器耗时。SSE 的 `answer_delivery` 是每次获授权发送，回放或多订阅会再次增加。指标标签使用枚举状态，受保护的 Actuator 指标只接受配置的本机访问密钥。 [事件协议与端点](a17-journal.md) · [故障边界](reliability.md#a12-双服务故障验收)

## 评测结论与剩余限制

DocPilot 的 `docs/a15-evaluation.md` 和 `evaluation/a15-holdout-results.json` 记录完整独立对照。向量 Recall@1/3/5 保持 78%/92%/95%。正确拒答从 9/14 变为 10/14，冲突从 0/7 变为 1/7，正确支持从 36/50 降为 34/50、误拒从 8/50 增为 10/50。56 条引用均通过回读与权限验证，锚点精度为 83.93%。英问中、中问英各有 4 道有答案题，正确支持均为 0。混合和重排序未改善正确支持，默认保持向量召回。现有结果体现证据筛查的取舍，跨语言、复杂冲突与充分性仍需改进。

DocPilot 的 `docs/a20-performance.md` 记录本机真实 Chroma 与 E5 的 6、24 文件规模，以及真实读写重叠测试。文件为小型合成数据，结果适用于本机对照。原跨用户、删除和事件顺序验证用真实数据库。活动任务随机崩溃、外部模型生成与计费、Token 流、自动物理回收旧日志、OCR、长时间生产负载、公网部署及 GitHub 托管 CI 仍有待实现或验收。尚无证据表明任意运行节点崩溃都可以无条件续跑。
