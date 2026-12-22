# 问答任务、续传与多实例

[前端](../frontend/README.md)只访问 `/api/documind`。同一会话按轮选择模式。下面的请求示例需要用真实知识库 ID 和本轮唯一的 `requestId` 替换占位值，发送后会创建会话并可能调用模型。

```json
{"requestId":"example-turn-1","question":"两份手册的生效条件有哪些差异？","mode":"AGENT","kbIds":["KB_ID"]}
```

| 模式 | 问题上限 | 资料与会话 |
| --- | --- | --- |
| 快速回答 `QUICK` | 2000 个 Unicode 码点 | 最多 6 个库，可仅使用附件。前端只在未选资料时允许直接对话。使用本地历史与摘要 |
| 智能推理 `AGENT` | 8000 个 Unicode 码点 | 选 1 至 6 个库，可附带附件，禁止直接对话。记忆与工具由 [Keel](agent.md) 管理 |

前端以 `GET /rag/v3/modes` 的响应决定是否展示智能推理。新会话不传 `conversationId`，后续使用服务端返回的 ID。会话重命名限 1 到 128 个 Unicode 码点。请求约束见 [RagChatRequest](../backend/documind-L3-rag/src/main/java/com/documind/rag/controller/dto/RagChatRequest.java) 和 [ChatTaskService](../backend/documind-L3-rag/src/main/java/com/documind/rag/service/ChatTaskService.java)。

## 接收、重试与接管

1. 通过带鉴权的 `POST /rag/v3/chat` 提交。服务端按用户和 `requestId` 去重，核对请求内容。同一会话同一时刻只能有一个运行中任务。任务、用户消息和助手消息在同一事务内登记。
2. 首次成功后从 `meta` 读出 `conversationId`、`taskId` 和 `messageId`。若提交结果不明，保留原请求体和请求 ID。重复的相同请求可收到 HTTP 409、`RAG_REQUEST_EXISTS` 和已有任务信息，转入续传。HTTP 429 表示繁忙，按 `Retry-After` 退避。
3. 已知任务 ID 时，通过 `GET /rag/v3/resume?taskId=…` 接管订阅。前端连接中断后最多自动重连两次。新订阅接收最新状态，旧订阅收到 `replaced` 后停止。接管不会重新发起模型请求。
4. 需要停止生成时调用 `POST /rag/v3/stop?taskId=…`。切换页面只断开本地订阅，服务端另有断线宽限期。已绑定到消息的附件不可再次发送。

| SSE 事件 | 客户端处理 |
| --- | --- |
| `progress` | 展示阶段。第一条进度事件不代表已生成首字 |
| `message` | 追加 `type=response` 的正文增量。按序号去重 |
| `snapshot` | 替换全文和序号。已结束任务的持久化快照可从序号 1 重新开始 |
| `sources` | 更新本轮来源，允许空列表 |
| `finish`、`cancel`、`error` | 分别处理成功、取消和失败。终态后不再追加正文 |

事件定义见 [RagEvents](../backend/documind-L3-rag/src/main/java/com/documind/rag/stream/RagEvents.java)，服务端发送与终态重放见 [RagChatService](../backend/documind-L3-rag/src/main/java/com/documind/rag/service/RagChatService.java)，客户端解析见 [stream.ts](../frontend/src/api/stream.ts)。知识库问答可先推送核验进度，再发布正文。查看时延要区分首个事件、首个正文片段和完成时间。

## 历史与附件

- [RagHistoryStore](../backend/documind-L3-rag/src/main/java/com/documind/rag/history/RagHistoryStore.java) 为快速回答加载近期消息与已有摘要。默认最多 8 轮、4000 个历史字符，摘要上限 1600 个字符。[AsyncConversationSummaryDispatcher](../backend/documind-L3-rag/src/main/java/com/documind/rag/service/AsyncConversationSummaryDispatcher.java) 异步处理较早轮次。历史用于理解指代，不能替代当前问题的引用。
- `POST /chat/attachments` 接受 `file`。每轮最多 5 个不同附件，必须归当前用户所有、就绪、未绑定且未过期。单个文件最多 50 MiB，图片单张最多 10 MiB、合计最多 20 MiB。图片问答还需要可用的视觉模型，本机模板未设置默认视觉模型。
- 文档通过 `GET /chat/attachments/{id}/extraction` 预览解析结果。图片通过授权资源句柄读取。历史消息中的 `images` 和 `attachments` 分别保存图片和文档。聊天附件不会自动成为知识库文档。详见 [ChatAttachmentService](../backend/documind-L3-rag/src/main/java/com/documind/rag/attachment/ChatAttachmentService.java)。

## 多实例与故障验证

开启 `rag.cluster.enabled` 时，PostgreSQL 保存消息、任务、执行租约与终态，Redis 保存活动快照和订阅状态。[ChatTaskCluster](../backend/documind-L3-rag/src/main/java/com/documind/rag/service/ChatTaskCluster.java) 每 2 秒处理租约，约每 200 毫秒同步活动快照。一个节点执行生成，其他节点可续传或取消。执行节点失联后，恢复逻辑保留可恢复的文本并将任务标为 `FAILED / OWNER_LOST`。默认整轮超时 300 秒，断线宽限期 60 秒。

[双实例验证脚本](../deploy/verify-chat-cluster.py)用两个临时 JVM、临时 PostgreSQL、Redis、RustFS 和本机模型替身验证跨节点行为。脚本使用 Docker 和可用的 RocketMQ，故障用例会结束其中一个测试 JVM。它对本机资源有实际开销，结果用于验证任务协议。真实模型时延见 [DM200](../evaluation/README.md)。

需要复现时从仓库根目录执行。`--levels` 只调整并发档位，其他故障场景仍会执行。

```sh
mvn -ntp -f backend/pom.xml -DskipTests package
python3 deploy/verify-chat-cluster.py --levels 1,5
```

核对重复提交是否只创建一个任务、接管后文本是否完整、取消后是否停止追加、过载是否明确拒绝，以及执行节点退出后存活节点能否继续同一会话。
