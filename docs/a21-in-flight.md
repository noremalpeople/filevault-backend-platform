# A21 SSE 执行中崩溃与检查点恢复

Windows 上连接真实 MySQL，启动独立 Java 与 Python 测试进程。DocPilot 使用临时 Chroma 和 SQLite，只执行本地检索。测试在真实 LangGraph 下一节点执行前暂停，先从实际 HTTP 会话确认 SQLite 记录待恢复请求，再从真实 MySQL 确认任务为 `ACTIVE` 且有已持久化事件。测试入口里的暂停与观测只用于测试进程。 [测试场景](../scripts/verify-journal-restart.mjs) · [DocPilot 测试入口](../scripts/hold-docpilot-checkpoint.py)

| 故障 | 验证结果 |
|---|---|
| Java 在第 8 条事件后被强制终止，Python 仍在执行 | 重启后登录，使用原 runId 和游标 8 发送 GET。确认 Java 连接了仍存活的 Python 事件流后恢复执行，补回 8 条连续事件，包含回答和完成，历史只提交一轮 |
| Python 在第 8 条事件后被强制终止，Java 仍在运行 | 原流持久化 `FAILED / RUN_INTERRUPTED`，且无回答。重启后历史保留 SQLite 中待执行请求。用新 runId、原 requestId 显式恢复，正常完成，保存一轮 |
| 恢复后的授权 | 跨账号检查状态返回 404，源文件软删除后回放返回 404 |

[原始结果](a21-in-flight-result.json)

FileVault AI 根目录执行下列入口，需要已构建的 Java、Vue、本机 MySQL 与已安装的 DocPilot。脚本只终止自己启动的测试进程。测试使用合成账号和文件，结果可写入 Git 忽略的 `.local`。

```powershell
$env:FILEVAULT_JOURNAL_RESULTS = '.local/a21-crash-proof.json'
.\scripts\start-filevault-ai.ps1 -SkipBuild -VerifyInFlight
```

这里验证了一个已保存检查点的执行边界。Java 在 Python 存活时可以按游标重新订阅。Python 若已经退出，恢复由用户显式触发。检查点尚未写入、数据库损坏或两进程在任意时刻同时崩溃的全覆盖仍待验证。 [已完成任务的双进程重启验收](a17-journal.md)
