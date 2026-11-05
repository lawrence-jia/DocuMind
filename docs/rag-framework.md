# RAG 基础框架：按业务流程阅读源码

> 2026-11-04 更新：单库聊天、SSE、停止、引用与前端协议现已接通，并完成隔离浏览器验收；下文部分骨架阶段说明为历史设计，最新交付状态与部署限制以 ToDO.md 和 backend/README.md 为准。

当前包含 RAG 框架、可复用检索/Prompt 部件、会话任务持久化和 L1 配置驱动 ChatClient，尚未接入整轮问答。沿用 L1～L5 五层与公共 L0；`documind-L3-rag` 由 L5 装配，向下依赖 L2 和 L1。

## 当前能做什么

| 能力 | 本轮状态 |
|---|---|
| Maven 模块、依赖与 Spring 装配 | 已实现 |
| 普通用户选择共享库 | GET /rag/knowledge-bases，仅返回 id/name |
| 问题向量化和基础召回 | 可在 Java 层调用，已接既有业务检索服务 |
| 证据预算、引用和 Prompt | 可在 Java 层调用，有定向测试 |
| ChatClient、聊天请求和 SSE 协议 | 已有配置驱动的 OpenAI 兼容 ChatClient；L3 SSE 发送仍待接入 |
| 会话/消息/任务持久化 | 已有 L3 服务、会话管理接口、引用 JSONB 和任务表迁移；尚未接入聊天编排 |
| POST /rag/v3/chat | 对合法请求返回 HTTP 501，避免无生命周期保障的伪成功 |
| 前端聊天页接入 | 后续步骤；本轮未把旧 GET 问题请求改为新 POST |

## 1. 用户选择知识库：Controller → L2 只读目录

`RagChatController.knowledgeBases` 取得当前登录上下文，再调用 `KnowledgeBaseCatalog.listReady`。当前采用共享知识库，普通用户也可选择；已有 `/knowledge-base/**` 管理接口仍要求管理员。

`KnowledgeBaseCatalog` 属于 L2，因为“已删除的库不可见”“未完成初始化不可用”都是知识库业务规则。其实现通过 Mapper 的逻辑删除过滤和 init_status=ready 查询，返回 Scope 记录，不向 L3 传可修改的 DO。

Scope 内含 Collection 和 Embedding 模型 ID，供服务器编排使用；Controller 再映射为 KnowledgeBaseOption，只对浏览器返回 id/name。浏览器不能自行决定向量表空间或模型服务 URL。

## 2. 用户提问：先固定边界，暂不生成

RagChatRequest 规定 question、kbIds、conversationId、requestId。第一版限制单库，问题不能为空且最多 2000 个 Unicode 码点。HTTP 使用 CodePointLength，服务层使用 codePointCount，两处口径一致，避免 emoji 被当成两个字符；这仍然不是精确 Token 计数。

Controller 不接收 userId；真实身份来自后端上下文。`ChatTaskService.begin` 已实现 requestId 幂等和 conversationId 归属校验：相同用户和请求 ID 只能有一条任务，原始请求内容不一致则拒绝。但 chat HTTP 入口暂未调用该服务。

当前仍返回 501：模型和 SSE 尚未接入，不先登记无人执行的任务，也不伪造 finish。

## 3. 检索：L3 只编排，不重写业务 SQL

`RagRetrievalService.retrieve(kbId, question)` 顺序为：

1. 校验问题，调用 L2 requireReady 确定实际 Scope。
2. 使用 scope.embeddingModel 调用 L1 EmbeddingService。
3. 将结果转为 float[]，传给 L2 KnowledgeVectorSearchService。
4. 只保留有限、达到 maxDistance 阈值的结果，返回不可修改的命中列表。

关键是模型与空间绑定：知识库用 A 模型入库，问题也必须用 A 模型生成向量，不能取全局默认 B 模型后硬查。实际 Provider 已有条数/维度/有限值校验，L2 检索也校验查询向量。

L2 在 SQL LIMIT 之前过滤启停、删除与空间归属。L3 不绕过它直接查向量表，也不在拿到有限候选后再过滤禁用块。

余弦距离越小越相似，筛选条件是 distance <= maxDistance。正常无命中返回空 hits，后续编排应给出无依据提示；模型或数据库异常仍抛出，不能伪装成“没有相关知识”。

## 4. Prompt：预算内的证据才对应可展示引用

`RagPromptBuilder` 遍历实际命中块，跳过空正文，在 maxContextChars 内选取正文；截断使用 codePointCount 和 offsetByCodePoints，避免截断 emoji 的 UTF-16 代理对。

加入证据之后才分配引用序号，因此 [来源1] 等编号与真正送入 Prompt 的来源一致。RagCitation 保存 kbId、docId、chunkId、实际 snippet 和 distance；任务收尾服务已能将此列表保存为消息的 sources JSONB 快照，真实聊天编排尚未调用。

系统消息只含固定回答规则；问题和序列化的证据放入用户消息。用 JSON 转义保持证据为结构化数据，不能把这视作对恶意文档的绝对提示注入防护。规则要求不编造来源、证据不足明确说明，后续仍应校验返回引用是否属于本次证据集合。

没有可用证据时 Builder 明确拒绝构造请求，后续上层应走无依据分支，避免无证据仍默认让模型自由回答。

证据字符预算不包含系统规则、问题、元数据和 JSON 包装，因此不是完整 Prompt 的精确 Token 上限。真实 Provider 接入时仍需核对模型上下文长度。

## 5. ChatClient：供应商协议留在 L1

接口拆成 newCall、execute(listener)、cancel：先拿到调用句柄，后续 L3 才能登记它供停止生成使用。

execute 阻塞读取真实增量，正常返回表示模型流结束，异常由供应商适配器抛出；它应由 L3 的有界执行器调用。cancel 允许另一线程调用，必须幂等并关闭真实 HTTP 连接。

L1 不返回 SseEmitter，不访问会话表，不决定 finish。它只知道模型请求、消息和文本增量。L3 后续负责把增量转换成 SSE，并在消息/引用成功落库后发送 finish。

ChatRequest 复制消息列表，RagPreparedPrompt 与来源列表也复制为不可修改列表。这样后续并发发送或保存时，不会因为外部清空原 List 而丢失消息或引用。

`ConfiguredChatClient` 已作为真实 ChatClient Bean，通过 `ai.chat.candidates` 按模型 ID 和协议选择适配器；第一版提供 `OpenAiCompatibleChatAdapter`，支持配置 API 基础地址、环境变量密钥、模型名与超时，不绑定 Ollama。配置示例与加载方式见 backend/README.md 和 `application-chat.example`。

适配器发送 Chat Completions SSE 请求，按有界事件读取增量，验证 stop/[DONE]，支持单次执行和跨线程取消；用户主动停止与 OkHttp 总超时分开分类。连接重试、重定向及可重放请求体均禁用，不自动切换模型。截断、工具调用、拒绝和断流均失败，不输出假成功。`max-tokens-field` 支持 `max_tokens` 或 `max_completion_tokens`。

这只是模型传输层，L3 尚未调用，任务终态和前端 SSE 仍由后续编排负责。没有外部供应商真机联调，也没有启用本机真实模型。

## 6. SSE：先定义协议，后实现生命周期

RagEvents 定义 meta、message、sources、finish、error、cancel。正文增量字段为 type=response、delta，沿用现有前端的主要字段习惯。

meta 将来携带 conversationId/taskId/messageId，sources 携带证据快照，finish 携带最终消息与任务状态。类本身不发送事件，也不证明会话已落库。sources/error、POST JSON、取消等前端对接仍属于后续步骤。

## 会话与任务持久化

`ConversationController` 提供 GET `/conversations`、GET `/conversations/{id}/messages`、PUT/DELETE `/conversations/{id}`。列表与历史保持数组响应；可传 page/size，默认 1/50，上限每页 200。历史从最新一页取数，再按时间和消息 ID 正序返回。

`ChatTaskService.begin(userId, request)` 先校验知识库，再用短事务保存会话、用户消息、助手占位和 RUNNING 任务；重复请求返回原任务及 created=false，不能再次启动模型。请求指纹包含原始 conversationId，首次未传时重试也应保持不传。

任务唯一约束负责同用户 requestId 去重，部分唯一索引限制每个会话只有一条 RUNNING。唯一冲突回滚后在新事务内回查，避开 PostgreSQL 失败事务和 MyBatis 外层缓存。

complete/fail/cancel 与删除会话统一先锁会话，再裁决任务终态；答案、来源快照及终态一起提交。任务状态是唯一事实源，历史接口通过关联查询返回 status/taskId，不在消息表另存一套生成状态。删除会话时取消在途任务并软删除消息，迟到完成不能恢复历史。

`ChatTaskRecoveryJob` 每分钟处理至多 200 条过期任务，每条独立事务，默认任务总期限 300 秒。成功发布使用数据库 clock_timestamp() 检查截止时间，不自动重试模型；进程崩溃后未落库的增量无法恢复。

旧库先执行 `docs/database/migrations/20261103_rag_conversations.sql`，新库使用更新后的全量 schema。脚本不会由应用自动执行；L5 已增加 RAG Mapper 扫描。本步骤不实现反馈写入、真实模型取消或 SSE。

## 建议阅读顺序

1. backend/pom.xml 与 documind-L5-app/pom.xml：模块如何装配。
2. L3 RagChatController、RagChatRequest：用户提交什么，当前返回什么。
3. L2 KnowledgeBaseCatalog/DefaultKnowledgeBaseCatalog：共享库业务边界。
4. L3 RagRetrievalService：问题 → 模型 → 向量召回。
5. L3 RagPromptBuilder、RagCitation、RagPreparedPrompt：命中 → 预算 → 引用 → 模型消息。
6. L1 ConfiguredChatClient、ChatProtocolAdapter、OpenAiCompatibleChatAdapter：配置路由、流读取与取消连接。
7. L3 RagEvents：后续如何接 SSE，而不把传输成功误当业务成功。

## 本轮验证

启动模块及其下层依赖编译通过；2026-10-29 的 19 项新框架相关定向测试通过（含 1 项隔离 PostgreSQL 集成测试），覆盖模型与空间选择、距离阈值、错误传播、Unicode 预算、引用对应、DTO 校验、明确 501、Spring 配置绑定和共享库真实数据库过滤。

2026-11-03 持久化及现有 L3 回归共 50 项定向测试通过，0 失败/错误/跳过，其中 25 项使用真实 PostgreSQL 随机 schema。覆盖迁移重复执行与旧数据保留、JSONB、用户隔离、并发请求幂等、单会话并发、终态/删除竞争、数据库实时时钟截止检查及写入故障整体回滚。测试未迁移业务 schema；具体命令见 backend/README.md。没有运行全量测试、没有调用真实 Chat 模型，也未启动完整业务环境做浏览器联调。
