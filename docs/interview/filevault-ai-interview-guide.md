# FileVault AI 面试手册

## 1. 为什么拆分 Java 和 Python？

- **基础知识** 服务边界以职责和信任划分。
- **项目实现** Java 负责文件业务一致性，Python 负责文档计算。
- **关键位置** [AiIndexer.java](../../backend/src/main/java/com/filevault/ai/AiIndexer.java)，并参阅独立 DocPilot 仓库的 `app/main.py`。
- **答法** 将 CPU 工作隔离到独立进程，通过本机契约处理故障。
- **常见追问** 谁负责重试？
- **易错点** 跨进程没有共享事务。

## 2. 为什么 FileVault 负责身份认证？

- **基础知识** 资源授权必须绑定服务端主体。
- **项目实现** Java 从 Spring Session 提取当前账号并查询文件 owner。
- **关键位置** [AiAccess.java](../../backend/src/main/java/com/filevault/ai/AiAccess.java)，并参阅独立 DocPilot 仓库的 `app/main.py`。
- **答法** AI 只接受 Java 校验后的最小权限文档范围。
- **常见追问** 已有分享链接能查询吗？
- **易错点** 分享令牌不等于 Session。

## 3. 双服务如何安全通信？

- **基础知识** 应用层共享密钥对等验证。
- **项目实现** 仅回环 URL，密钥由环境传入且常量时间验证。
- **关键位置** [DocPilotClient.java](../../backend/src/main/java/com/filevault/ai/DocPilotClient.java)，并参阅独立 DocPilot 仓库的 `app/main.py`。
- **答法** 把内部接口与公开 API 隔开，并对调用规定超时。
- **常见追问** 如何轮换密钥？
- **易错点** 回环不足以鉴别调用者。

## 4. RAG 经历哪些步骤？

- **基础知识** 离线索引和在线检索分离。
- **项目实现** 验证 SHA、受限解析、分块、编码、写索引、检索和回读引用。
- **关键位置** [AiIndexer.java](../../backend/src/main/java/com/filevault/ai/AiIndexer.java)，并参阅独立 DocPilot 仓库的 `app/retrieval.py`。
- **答法** 在线只查询用户授权范围的候选，再组织证据。
- **常见追问** 索引失败怎么办？
- **易错点** 输入存在与索引可用是两个状态。

## 5. Embedding 如何得到向量？

- **基础知识** 编码、池化、归一化。
- **项目实现** E5 用 query/passage 前缀，按 attention mask 池化。
- **关键位置** [AiDocumentsController.java](../../backend/src/main/java/com/filevault/ai/AiDocumentsController.java)，并参阅独立 DocPilot 仓库的 `app/retrieval.py`。
- **答法** CPU 量化模型生成 384 维向量，余弦距离排名。
- **常见追问** 向量维度能热切换吗？
- **易错点** 模型切换意味着索引换代。

## 6. 为什么配置分块与重叠？

- **基础知识** 上下文完整性和检索粒度互相制约。
- **项目实现** 240/35 首位召回更高，450/60 前五覆盖更高。
- **关键位置** [AiIndexer.java](../../backend/src/main/java/com/filevault/ai/AiIndexer.java)，并参阅独立 DocPilot 仓库的 `evaluation/run.py`。
- **答法** 同语料测量再选参数，中文和多段问题应单独分析。
- **常见追问** 指标为何一升一降？
- **易错点** 重复分块不应重复计入文档召回。

## 7. 向量库和 MySQL 的区别？

- **基础知识** 近邻查询与关系约束的目标不同。
- **项目实现** MySQL 保存可信版本和任务，Chroma 储存向量和引用。
- **关键位置** [AiRepository.java](../../backend/src/main/java/com/filevault/ai/AiRepository.java)，并参阅独立 DocPilot 仓库的 `app/retrieval.py`。
- **答法** 以数据库权限为准，向量库仅用于候选召回。
- **常见追问** 能把权限存在 Chroma 吗？
- **易错点** 向量过滤不能替代业务授权。

## 8. Chroma 如何持久化？

- **基础知识** 索引目录跟随进程外的数据生命周期。
- **项目实现** PersistentClient 使用本机目录和版本化 collection。
- **关键位置** [AiIndexer.java](../../backend/src/main/java/com/filevault/ai/AiIndexer.java)，并参阅独立 DocPilot 仓库的 `tests/test_restarts.py`。
- **答法** 真重启后重新打开向量库，验证同一证据可召回。
- **常见追问** 如何迁移数据目录？
- **易错点** 运行中的 Windows 文件句柄会影响拷贝。

## 9. 怎样让引用准确？

- **基础知识** 引用要可追溯并区分相关性。
- **项目实现** 解析器产生位置，生成引用只能指向回读的 chunk。
- **关键位置** [AiAccess.java](../../backend/src/main/java/com/filevault/ai/AiAccess.java)，并参阅独立 DocPilot 仓库的 `app/documents.py`。
- **答法** 文件名由 Java 填充，页码和行号来自实际内容。
- **常见追问** 正确位置是否证明观点？
- **易错点** 引用完整性与回答准确性不同。

## 10. 怎样避免跨用户检索？

- **基础知识** 对对象、会话和返回结果多重验证。
- **项目实现** Java 校验所有权，Python 按 owner + 文件版本过滤。
- **关键位置** [AiAccess.java](../../backend/src/main/java/com/filevault/ai/AiAccess.java)，并参阅独立 DocPilot 仓库的 `app/retrieval.py`。
- **答法** 前端传 ID 只是选择条件，最终范围由服务端导出。
- **常见追问** 合法 fileId 能否被猜测？
- **易错点** UUID 不构成权限机制。

## 11. 如何使旧索引失效？

- **基础知识** 权限失效与物理清理可以分开。
- **项目实现** 软删除即时影响范围判定，任务异步清理向量。
- **关键位置** [AiRepository.java](../../backend/src/main/java/com/filevault/ai/AiRepository.java)，并参阅独立 DocPilot 仓库的 `app/main.py`。
- **答法** 旧向量即使保留也不在新授权范围内。
- **常见追问** 下载中途删除会怎样？
- **易错点** 避免声称能撤回已经发送的数据。

## 12. LangGraph 与单次调用差异？

- **基础知识** 图显式表达状态、路由和节点。
- **项目实现** 固定节点处理搜索、阅读与组织输出，SQLite 保存状态。
- **关键位置** [AiConversationController.java](../../backend/src/main/java/com/filevault/ai/AiConversationController.java)，并参阅独立 DocPilot 仓库的 `app/agent.py`。
- **答法** 可定位检索、回读与模型错误，并从 checkpoint 继续。
- **常见追问** 为什么不全交给模型决策？
- **易错点** 本项目是受控图，非任意自治调用。

## 13. Agent 如何选择工具？

- **基础知识** 按可信请求意图决定可执行工具。
- **项目实现** question、summary、compare 等由校验后的任务类型路由。A9 真实运行本地固定工具流程及 MCP。外部模型自主工具规划待验证。
- **关键位置** [AiConversationController.java](../../backend/src/main/java/com/filevault/ai/AiConversationController.java)，并参阅独立 DocPilot 仓库的 `app/agent.py`。
- **答法** 固定小集合只读操作，文档文字不能改变路由。
- **常见追问** 工具故障后如何恢复？引用读取失败时图保留待处理请求，使用原 requestId 重试回读。
- **易错点** 批读与任意递归工具是两种机制。

## 14. Checkpoint 如何恢复？

- **基础知识** 持久状态和请求幂等必须配套。
- **项目实现** 线程范围绑定 owner，恢复使用相同的 requestId。
- **关键位置** [AiConversationController.java](../../backend/src/main/java/com/filevault/ai/AiConversationController.java)，并参阅独立 DocPilot 仓库的 `tests/test_restarts.py`。
- **答法** 按原图未完成节点恢复，同请求完成后可返回已保存结果。
- **常见追问** 重新发请求会怎样？
- **易错点** 换 requestId 不等于恢复。

## 15. MCP 与普通工具区别？

- **基础知识** MCP 定义跨进程发现和协议调用。
- **项目实现** stdio FastMCP 工具调用 Java 私有搜索 API。
- **关键位置** [AiDocumentsController.java](../../backend/src/main/java/com/filevault/ai/AiDocumentsController.java)，并参阅独立 DocPilot 仓库的 `app/mcp_server.py`。
- **答法** LangGraph 节点直接执行 Python 函数，MCP 工具走用户 Session。
- **常见追问** MCP 为什么不用服务密钥？
- **易错点** 防止工具取得全量内部权限。

## 16. Prompt Injection 如何防护？

- **基础知识** 不可信数据不能提升权限。
- **项目实现** 图固定工具，结构化引用白名单，发送给模型前重审范围。
- **关键位置** [AiConversationController.java](../../backend/src/main/java/com/filevault/ai/AiConversationController.java)，并参阅独立 DocPilot 仓库的 `app/llm.py`。
- **答法** 用能力边界和权限控制处理越权，提示词只能辅助。
- **常见追问** 内容会误导语义答案吗？
- **易错点** 安全边界不能保证无幻觉。

## 17. 外部模型有什么隐私问题？

- **基础知识** 证据离开信任边界后受供应商规则约束。
- **项目实现** 全局开关和逐请求同意，选中证据、即时复核、默认本地。
- **关键位置** [AiConversationController.java](../../backend/src/main/java/com/filevault/ai/AiConversationController.java)，并参阅独立 DocPilot 仓库的 `app/llm.py`。
- **答法** 只发送受权的必要片段，并维护本机无外部调用流程。
- **常见追问** 撤销授权能删除供应商数据吗？
- **易错点** 已外发的数据需要独立合规流程。

## 18. 怎样评估 RAG？

- **基础知识** 分开评价召回、引用和答案。
- **项目实现** 保留旧 21 题。A9 用 26 道开发题选规则，旧题作回归保护线，最终用新主题的 24 道独立留出题验证。
- **关键位置** [AI 集成](../ai-integration.md)，并参阅独立 DocPilot 仓库的 `evaluation/a9.py` 和 `evaluation/a9-test-results.json`。
- **答法** 在同一批候选上比较筛查前后。留出集 Recall@5 保持 92.31%，正确拒答从 0/11 到 2/11，误拒从 0/13 到 1/13。
- **常见追问** 为什么没有回答准确率？
- **易错点** 使用本地证据模式完成的实验不能替真实模型打分。

## 19. 如何排查检索不准确？

- **基础知识** 按解析、分块、候选、阈值层排查。
- **项目实现** A9 逐题记录候选顺序、位置、局部 E5 信号、词面覆盖和是否匹配标注。检索返回相似分块，问答再筛查这些分块。
- **关键位置** [AiAccess.java](../../backend/src/main/java/com/filevault/ai/AiAccess.java)，并参阅独立 DocPilot 仓库的 `evaluation/results.json`。
- **答法** 先核证据是否入库，再做分块、近义词、阈值和重排对照。
- **常见追问** 为什么不只提高向量阈值？主题相似度会混淆正确实体、细粒度属性和跨文档干扰。
- **易错点** 同一数据调参和报告有过拟合风险。

## 20. 如何降低模型成本？

- **基础知识** 控制输入、输出和调用频次。
- **项目实现** 默认本地、按范围取少量分块、有限输出与重试。
- **关键位置** [AiConversationController.java](../../backend/src/main/java/com/filevault/ai/AiConversationController.java)，并参阅独立 DocPilot 仓库的 `app/llm.py`。
- **答法** 减少需外发的候选和请求，成本需要供应商真实账单验证。
- **常见追问** 是否有模型缓存？
- **易错点** 不能把尚未实现的缓存写进结果。

## 21. 如何优化索引任务？

- **基础知识** 后台队列要有租约和幂等键。
- **项目实现** 文件版本唯一键、有界轮询、令牌更新和退避。
- **关键位置** [AiRepository.java](../../backend/src/main/java/com/filevault/ai/AiRepository.java)，并参阅独立 DocPilot 仓库的 `app/retrieval.py`。
- **答法** 将耗时传输放在短事务外，重复写同一分块 ID。
- **常见追问** 租约超时后旧 worker 呢？
- **易错点** 只有当前令牌能更新任务。

## 22. Python 进程不可用时怎样处理？

- **基础知识** 设置边界超时和稳定错误。
- **项目实现** Java 映射 503，索引任务对临时故障重试。
- **关键位置** [DocPilotClient.java](../../backend/src/main/java/com/filevault/ai/DocPilotClient.java)，并参阅独立 DocPilot 仓库的 `app/main.py`。
- **答法** AI 服务降级，原文件上传下载继续由 Java 处理。
- **常见追问** 哪些错误不重试？
- **易错点** 超过大小或解析无效属永久错误。

## 23. 为什么 Java 不直接接 LLM？

- **基础知识** 模型只是文档分析链路的一环。
- **项目实现** Java 保持原权限域，Python 聚合 CPU 模型、Chroma、图工具。
- **关键位置** [AiIndexer.java](../../backend/src/main/java/com/filevault/ai/AiIndexer.java)，并参阅独立 DocPilot 仓库的 `app/agent.py`。
- **答法** 独立计算栈有利于本地部署和隔离故障。
- **常见追问** 是否必然需要 Python？
- **易错点** 双进程增加了运维和通信成本。

## 24. 当前工程限制是什么？

- **基础知识** 测试范围决定可以作出的承诺。
- **项目实现** 单机、同步结果、无 OCR 或流式，真实外模未验收。
- **关键位置** [DocPilotClient.java](../../backend/src/main/java/com/filevault/ai/DocPilotClient.java)，并参阅独立 DocPilot 仓库的 `docs/limitations.md`。
- **答法** 把本机功能和公开生产承诺分开，明确无答案误召回。
- **常见追问** 为何不能称生产可用？
- **易错点** 少量本机样本不能代表公网吞吐。

## 25. 怎样升级生产系统？

- **基础知识** 扩展前明确 SLO、权限和数据生命周期。
- **项目实现** 现有授权、幂等及合成评测可作为回归基线。
- **关键位置** [AiRepository.java](../../backend/src/main/java/com/filevault/ai/AiRepository.java)，并参阅独立 DocPilot 仓库的 `docs/security.md`。
- **答法** 先加入服务网络认证与隔离、持久队列、恢复演练和负载评测，再决定扩展索引。
- **常见追问** 如何实现删除合规？
- **易错点** 物理删除、备份和供应商保留需分别核对。
