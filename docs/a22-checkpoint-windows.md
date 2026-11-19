# A22 SQLite 写入边界与双进程崩溃验收

DocPilot 的 LangGraph 在执行和恢复时采用同步持久化。下一个图节点以已存储的检查点为边界。Java 仍在 MySQL 保存 SSE 序号及状态，并在需要时只读获取已保存的轮次。下列 Windows 测试启动独立 Java 与 Python，连真实 MySQL，使用临时 Chroma 与 SQLite，并只强制终止本次启动的进程。 [测试入口](../scripts/verify-journal-restart.mjs) · [仅测试的暂停点](../scripts/hold-docpilot-checkpoint.py)

| 窗口 | 故障操作与真实结果 |
|---|---|
| 本轮首个 SQLite 写入前 | 先完成第一轮。拦住第二轮的 SQLite 检查点和中间写入后强制终止 Python。MySQL 已记 2 条启动事件。原流以 `RUN_INTERRUPTED` 结束，未发起工具。Python 重启后第一轮内容和回放相同，第二轮无结果及待恢复检查点。用相同 ID 重送仍得到原终态，无工具事件 |
| SQLite 已提交本轮、Java 尚未收到回答 | 第二次运行在 SQLite 已提交、Python 尚未发送答案时，在同一测试步骤中强制终止 Java 和 Python。MySQL 当时为第 14 条事件且运行未完成。双进程重新启动后，重复 GET 和同 ID 重送得到同一结果，补回 `answer` 和 `complete`。历史两轮与崩溃前完全一致。恢复期间测试观察器确认没有调用 `Agent.run` |
| 当前权限变化 | 外用户不能查看任务状态。测试文件软删除后，原任务回放返回 404 |

首次写入前尚未持久化的当轮会明确中止。需要再次提问时使用新请求。已提交但未发布的回答可以在授权范围内从 SQLite 读取。过期回放、磁盘损坏、机器掉电和其他崩溃交错顺序没有纳入这两个用例。 [原始结果](a22-checkpoint-result.json)

在 FileVault AI 根目录执行，使用已经构建的后端和前端。

```powershell
$env:FILEVAULT_JOURNAL_RESULTS = '.local/a22-checkpoints.json'
.\scripts\start-filevault-ai.ps1 -SkipBuild -VerifyCheckpointWindows
```

[A21 写入后的执行中恢复](a21-in-flight.md) · [SSE 协议与完整重启测试](a17-journal.md)
