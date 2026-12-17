# 检索问答全流程

## 检索入口

三处调用共用 `RetrievalPipeline`、`RagRetrievalService` 和 `RagPromptBuilder`。表中的路径省略了 `/api/documind`。

| 入口 | 输入与行为 |
| --- | --- |
| `POST /rag/v3/chat` | 选择知识库后加载历史与附件，执行检索并流式回答。直接对话和仅附件问答跳过知识库检索 |
| `POST /rag/retrieval-feedback/{kb}/replay` | 只传 `question` 时按线上单库单轮流程处理，返回检索词、补查词、证据状态、候选阶段、位置和最终引用。可能调用模型改写或补查，跳过回答生成和会话写入 |
| 反馈学习中的补丁预览 | 传入固定检索词和待验证草稿，比较发布前后的证据，保留原文校验与提示词预算 |

显式传入 `queries` 时固定检索词，跳过自动改写、充分性判断和补查。回放可指定 `kinds`、`draft`、`topK`、`candidateBudget`。省略 `kinds` 时沿用线上反馈配置，空数组关闭反馈。历史时间仅在 `documind.benchmark.as-of` 启用时生效。回放没有原会话历史、附件和当时的实时负载。在这些输入不同的情况下，引用也可能不同。

## 从问题到引用

1. `plan` 先规范术语。本地配置默认只在有历史时判断是否需要补全指代。可通过 `rag.chat.intent-routing-enabled` 开启意图判断，闲聊、总结和附件请求可跳过检索。
2. `ParallelRecall` 在有界的 `ragRecallExecutor` 上并行执行向量、关键词和实体查询。相同模型的查询向量复用，多个子查询批量向量化和检索。数据库连接只在查库时占用。某通道失败时仍可采用其他有效结果，所有可用结果为空且发生异常时报告失败。
3. `RagRetrievalService` 按知识库、查询和通道顺序合并候选。RRF 采用 `权重 / (k + 名次)`，默认向量权重 0.7，关键词权重 0.3，k 为 60。可启用问题、区间或知识条目反馈。按配置使用 JEV、常规重排或 RRF 顺序。父块折叠、发布版本和补丁校验后再按预算选择证据。
4. `search` 对整组证据判断充分性。高相似度、向量与关键词结果重合、问题词覆盖率同时达标时跳过充分性模型调用。否则在 JEV 可用时进行集合判断。若证据为空或不足且允许补查，再生成一组新检索词。首轮和补查共享范围、时间点、草稿与候选预算。重复词被过滤，旧证据和新增证据合并后重新校验。
5. `prepare` 根据字符数、估算的证据 Token 和输入字节上限裁剪上下文，引用只取实际送入提示词的内容。默认部署使用 `HYBRID_LABELED`，要求标注模型补充。选择 `STRICT` 时空结果或明确判定不足走兜底，选择 `OPEN` 时允许依靠模型知识作答。关闭 JEV 时证据标记为 `UNCHECKED`，仍执行来源校验。

本地部署关闭额外的静态多跳扩展。动态补查由 `rag.chat.follow-up-enabled` 控制，最多一轮。取数据库、向量、JEV 和生成资源池的最高压力，低于 60% 时最多三个查询，达到 60% 后最多一个，达到 85% 后跳过补查。查询数还受 `max-search-questions` 约束。这里没有工具循环或跨 Agent 调用。

### 会话历史与异步增量摘要

- **历史窗口加载**：`RagHistoryStore` 按 `historyKeepTurns = 8` 与 `maxHistoryChars = 4000` 加载近期对话轮次，并读取 `t_conversation_summary` 中的已有摘要作为背景上下文。
- **异步摘要触发**：当累计轮次达到 `summaryStartTurns = 9` 且开启 `summaryEnabled = true` 时，`AsyncConversationSummaryDispatcher` 在 `ragSummaryExecutor` 中异步压缩较早对话（上限 `maxSummaryChars = 1600`），避免历史过长挤压检索证据预算。
- **对话附件**：若请求携带临时对话附件，`ChatAttachmentService` 从 `t_chat_attachment` 读取解析正文或 `resource://` 多模态图片引用，一并送入上下文组装。

## 任务与连接

问答服务通过 Flyway V23 的 PostgreSQL 序列 `rag_id_blocks` 领取互不重叠的 ID 段。每段 1024 个 ID，会话、消息、任务、附件、摘要、术语和追踪记录复用同一个分配器。发号无需主机名、进程号或雪花节点号。事务回滚和节点退出允许跳号，旧记录保持原 ID。ID 仍是十进制字符串，跨节点的先后顺序以时间字段为准。

`rag.cluster.enabled=true` 时，所有节点须连接相同的 PostgreSQL 和 Redis，并使用一致的检索配置、模型和时间设置。单个 Java 节点也可以打开这个开关。关闭后保留进程内续传和数据库终态回放。同一数据库上的所有节点应同时切换模式，避免新节点将未续租的旧任务视为离线。

| 动作 | 约束和结果 |
| --- | --- |
| 提交 | 每个 JVM 默认同时执行 4 个任务，最多排队 16 个。超限的新请求返回 HTTP 429、`RAG_BUSY` 和 `Retry-After: 1`，不创建消息 |
| 去重 | PostgreSQL 按用户和 `requestId` 唯一约束去重。相同内容重试返回 HTTP 409、`RAG_REQUEST_EXISTS` 和原任务 ID。不同内容复用 ID 会被拒绝 |
| 执行 | 只有创建任务的节点调用模型。本地持有可取消的模型请求和有界 SSE 写队列。每 2 秒批量更新运行中任务的 `update_time`，15 秒未更新即失效。过期任务无法续租或提交成功 |
| 续传 | `GET /rag/v3/resume?taskId=…` 先校验用户、会话和助手消息。Redis 保存最新文本、序号、阶段和订阅令牌，约每 200 毫秒同步一次。最后接管者接收快照，旧连接收到 `replaced`。终态读取 PostgreSQL |
| 断线 | 原生成继续。远端订阅约 4 秒无心跳即视为离开，之后使用断线宽限期，默认 60 秒。快照有效期 60 秒，运行时刷新，结束后删除正文 |
| 取消 | `POST /rag/v3/stop?taskId=…` 可发往任意节点。远端先提交取消状态，再通知执行节点中断。即使通知丢失，执行节点也会在下次续租发现终态 |
| 节点退出 | 其他节点获取会话锁并复核过期状态，将任务标记为 `FAILED/OWNER_LOST`，尽力保存最新快照并关闭运行中的追踪记录。快照间隔内的末尾内容可能丢失。不会重放生成请求 |
| 总超时 | 默认 300 秒，独立于订阅状态。任务提交与终态发布均受数据库约束，迟到的结果无法覆盖已取消或已失败任务 |

初始连接接收 `meta`、`progress`、`message`、`sources` 和 `finish`。接管后使用 `snapshot` 整体替换客户端文本，禁止追加同一快照。取消与失败分别通过 `cancel`、`error` 结束。连接和生成任务各有生命周期，跨实例只转移订阅。

## 观察和验证

链路按 `HISTORY`、`REWRITE`、`RETRIEVAL`、`PROMPT`、`LLM_PROVIDER` 记录耗时。检索阶段包含证据数量、状态和补查词。开启 `rag.chat.retrieval-diagnostics-enabled` 后附带候选阶段、原文位置与实际引用。补查阶段带 `followUp/` 前缀。

[双实例验证脚本与结果说明](../优化.md)覆盖幂等、订阅接管、取消、过载与节点退出。下一篇[异步任务](05-async-tasks.md)介绍文档处理任务。
