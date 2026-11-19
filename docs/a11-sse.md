# A11 流式文档会话

本文保留 A11 回环事件的历史协议与验收。当前浏览器协议、MySQL 日志和重启恢复见 [A17 持久化 SSE](a17-journal.md)。

浏览器仍只连接 FileVault。Java 使用现有 Session 与 CSRF 验证，并将内部回环 NDJSON 事件转为 SSE。Python 的定序事件来自实际 LangGraph 工具。返回正文和原文引用前，Java 再查当前会话归属、文档 SHA-256 和软删除状态。

| 接口 | 行为 |
|---|---|
| `POST /api/v1/ai/stream/chat`、`summarize`、`compare` | 验证 Session、CSRF 和范围，以 threadId + requestId 启动一轮，或连接到已有事件 |
| `GET /api/v1/ai/stream/{threadId}/{requestId}?after=N` | 重新授权，回放大于 N 的事件。此操作不会启动新一轮 |
| `DELETE /api/v1/ai/stream/{threadId}/{requestId}` | 验证 Session、CSRF 与会话归属，请求协作取消 |
| `GET /api/v1/ai/conversations?page=0` | 每页至多 30 条，按当前用户与创建时间排序，返回标题 |

事件包含 `queued`、`started`、`retrieval_started`、`retrieval_finished`、`tool_started`、`tool_finished`、`evidence_check`、`composing`、`answer`、`complete`、`error`。回答正文在一个 `answer` 事件中交付，模型 Token 流未验收。Vue 从最后收到的 ID 自动重连一次。服务重启或回放过期后可刷新会话，使用原 requestId 恢复 SQLite 保存的未完成节点。断开浏览器连接本身不会取消后台。

Python 回放默认保留约两分钟，上限 64 路记录。Java 同时转发最多 12 路。每轮 SSE 工具上限 8 个，默认流执行期限 45 秒。取消和超时在工具边界生效，底层单个阻塞操作可能继续到返回。已经提交的轮次仍可读取。原 SDK 同步端点保留。

Chrome 实测截断服务真实事件前缀后走 GET 回放，历史只新增一条记录。浏览器同时验收问答、引用、拒答、摘要、比较、刷新恢复和软删除后拒绝。引文保留真实页码、行号，点击文件名走现有权限校验下载原文件。
