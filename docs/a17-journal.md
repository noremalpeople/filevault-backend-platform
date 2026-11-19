# 持久化 SSE 与 Windows 重启验收

V9 新增 `ai_stream_runs` 与 `ai_stream_events`。任务键绑定 owner、会话及 runId，事件键再加递增序号。MySQL 事务确保答案发布与完成事件同时提交。取消和回答竞争在行锁下只有一个终态。事件只保存状态、工具名称、计数、耗时与受限错误码。正文及原文引用仍在 DocPilot SQLite 检查点，发布前按当前 Java 会话、文件归属和 SHA-256 复核。

```mermaid
sequenceDiagram
    participant B as Vue
    participant J as FileVault Java
    participant M as MySQL
    participant P as DocPilot
    participant Q as SQLite
    B->>J: POST 开始任务
    J->>M: 以用户和会话登记 runId
    J->>P: 独立收集器消费工具事件
    P->>Q: 保存完成轮次
    P-->>J: 实际工具事件与结果可用通知
    J->>M: 写入编号事件，记录结果指针
    B->>J: GET 以游标订阅或回放
    J->>M: 按序读取事件
    J->>Q: 经 DocPilot 按请求 ID读取已完成轮次
    J-->>B: 当前授权下转发 SSE
```

| 路由 | 语义 |
|---|---|
| `POST /api/v1/ai/stream/chat`、`summarize`、`compare` | 新任务的 runId 与 requestId 相同。重复提交连接既有同一任务 |
| `GET /api/v1/ai/stream/{threadId}/{runId}?after=N` | 回放编号大于 N 的事件。Java 可重新连接仍存活的 Python 事件源 |
| `GET /api/v1/ai/stream/{threadId}/{runId}/status` | 返回状态、任务标识和最后编号，检查当前授权 |
| `DELETE /api/v1/ai/stream/{threadId}/{runId}` | 持久化取消，向 DocPilot 发送协作取消信号 |

网络可能重送事件，Vue 由编号去重。刷新时根据 sessionStorage 中的任务 ID 和游标只读回放。显式恢复已中断的 Checkpoint 会用新的 runId 与原 requestId 执行。浏览器断开连接后，Java 收集器继续工作。进程中断后的在途任务若无法恢复已保存的 Python 结果，会进入中断终态，用户可以在已有 Checkpoint 时显式恢复。运行期限 100 秒，完成后回放可用一天，数据库保留状态与事件元数据。回放原文依赖 DocPilot 和 SQLite 可读。

在 FileVault AI 根目录启动测试：

```powershell
.\scripts\start-filevault-ai.ps1 -SkipBuild -VerifyJournal
```

测试使用合成文件、真实 MySQL、独立临时 Chroma 和 SQLite 目录以及真实 Java/Python 进程。两个订阅收到相同的 16 条编号事件。两个进程重启后，从游标 1 两次回放一致，历史仍只有一轮。跨账号查询与文件删除后回放被拒绝。样本中等待两个订阅响应头耗时 205.12 ms，样本数 1，包含本机 HTTP、权限检查和数据库轮询。

A20 再次运行同一验收，两个订阅响应头全部到达耗时 195.14 ms，两端都读取完整事件流为 204.71 ms。另一次 SSE 故障验收从 POST 到首条完整事件 226.69 ms。每项样本数均为 1，本机模型已加载，非生产容量数据。 [双订阅和重启原始计时](a20-journal-timing.json) · [首事件与故障记录](a20-sse-result.json)

A21 补测在检查点已保存、答案尚未完成时分别强制终止 Java 和 Python。 [执行中崩溃恢复步骤与原始结果](a21-in-flight.md)

A22 在 SQLite 检查点首写前终止 Python，并在完成记录已提交、回答尚未发布时同时终止两进程。 [两种写入窗口的复现及结果](a22-checkpoint-windows.md)
