# Java 后端设计

Java 后端按 `L0–L4` 七个 Maven 模块分层，内部遵循 Controller、Service、Mapper/Adapter 的请求处理链路，通过 Spring Boot 自动装配连接。`documind-L4-app` 负责启动入口、数据库迁移与全应用级运维/看板接口，其余模块分别承接基础底座、模型存储、文档解析、身份认证、知识库治理和 RAG 编排。

## 分层架构

后端在工程上拆为 7 个 Maven 子模块，编译期强制依赖单向向下；在运行时按“过滤器/拦截器 → Controller → Service → Mapper/Adapter”处理请求：

| 模块 | 包路径前缀 | 职责 |
| --- | --- | --- |
| `documind-L0-foundation` | `com.documind.foundation` | 统一响应 `Result`、A/B/C 错误码、全局异常处理、TTL 用户上下文 `UserContext`、RocketMQ 生产者封装、安全 HTTP 校验与文件格式探测 |
| `documind-L1-repository` | `com.documind.repository` | 外部系统与底层存储适配：LLM/VLM `ChatClient`、Embedding 路由、Rerank 与 `JevDecisionClient`、`PgVectorStoreService`、S3 对象存储与 `ResourceCatalog`、审计日志仓储 |
| `documind-L1-doc` | `com.documind.doc` | 纯无状态文档解析路由（`DocumentExtractor`）、块感知自适应分块（`DocumentChunkingService` / `AdaptiveSplitter`）与源码偏移对齐 |
| `documind-L1-identity` | `com.documind.identity` | Sa-Token 登录认证、角色权限、`AuthServiceImpl`（含 Redis 登录防爆破限流）与 `UserContextInterceptor` |
| `documind-L2-kb` | `com.documind.kb` | 知识库与文档生命周期、入库状态机与蓝绿发布（`KnowledgeDocumentIndexWriter`）、图片增强、后处理扇出、数据源同步与 `PgKnowledgeVectorSearchService` |
| `documind-L3-rag` | `com.documind.rag` | 会话历史与摘要、术语归一化与映射管理、查询改写、混合召回与重排（`RagRetrievalService`）、统一检索、按需规划与工具循环（`RetrievalPipeline`、`MinimalAgent`）、跨节点续传（`ChatTaskCluster`）、Prompt 防注入组装、SSE 输出、检索反馈学习、`RagTraceRecorder` 与 Trace 查询接口 |
| `documind-L4-app` | `com.documind.app` | 启动入口 `DocumindApplication`、Flyway 迁移（当前到 `V24`）、管理端配置、初始管理员引导、全局配置、仪表盘统计（Redis 60s 缓存）、运行态探活（`SystemRuntimeService`）、审计日志查询与头像管理 |

```mermaid
graph TD
    C["客户端请求"] --> F["Servlet Filter: KnowledgeUploadFilter<br/>(Redisson 上传并发信号量)"]
    F --> MW["Spring MVC 拦截器<br/>SaInterceptor (登录校验) → UserContextInterceptor (填充 UserContext)"]
    MW --> CT["Controller 层<br/>参数校验 (@Valid) / DTO 转换 / SSE 返回"]
    CT --> SV["Service 层<br/>业务编排 / 状态机 / 短事务"]
    SV --> MP["jOOQ Repository<br/>强类型 CRUD、分页与复合检索"]
    SV --> AD["L1-repository 适配层<br/>PgVectorStoreService / ChatClient / Embedding / S3"]
    SV --> MQ["MessageQueueProducer<br/>RocketMQ 普通 / 事务消息"]
    MP --> PG[("ParadeDB PG16")]
    AD --> PG
    AD --> S3[("RustFS S3")]
    AD --> EXT["外部模型 / docreader gRPC"]
```

关键约定：

- **持久化边界检查**：仓库通过 `scripts/check-persistence-boundaries.py` 静态扫描 Java 源码，强制规定全后端统一使用 jOOQ `DSLContext` 与强类型 Schema（`com.documind.jooq.Tables`），禁止 `MyBatis-Plus`、`MyBatis`、`JdbcTemplate` 与 `*Mapper.xml`，禁止 Controller 层直接注入 `DSLContext`，同时禁止 `SELECT *`；
- **事务不包模型调用**：Embedding、Rerank、LLM 等外部 HTTP 调用均在数据库事务外完成，避免慢请求占用 HikariCP 连接池；
- **跨线程上下文传递**：`UserContext` 底层使用 Alibaba `TransmittableThreadLocal`，配合线程池或显式传递，保证异步消费时操作人身份不丢失。

## 依赖装配与启动流程

后端入口是 `documind-L4-app` 中的 `DocumindApplication`：

- `@SpringBootApplication(scanBasePackages = "com.documind")`：扫描 `L0–L4` 全部模块的 Spring Bean（含 jOOQ `@Repository` 持久层）；
- `@EnableScheduling`：启用定时任务（Outbox 派发、租约恢复、数据源同步、清理任务）；
- `@EnableLogRecord(tenant = "documind", proxyTargetClass = true)`：开启 `bizlog-sdk` 操作审计代理。

```mermaid
flowchart TD
    A["DocumindApplication.main()"] --> B["加载 deploy/application.yml 与 deploy/.env"]
    B --> C["Flyway 迁移 (DatabaseMigrations)<br/>校验 baseline 契约后执行未应用的迁移"]
    C --> D["HikariCP / Redisson / RocketMQ 自动装配"]
    D --> E["StorageInitializer (@PostConstruct)<br/>Redisson 加锁创建 3 个 S3 桶"]
    E --> F["EmbeddingDimensionStartupCheck (ApplicationRunner)<br/>核对模型、配置与两张向量表的维度"]
    F --> G["InitialAdminRunner (ApplicationRunner)<br/>按需初始化默认管理员账号"]
    G --> H["Tomcat 监听 :9090 (/api/documind)<br/>@Scheduled 巡检任务就绪"]
```

> 说明：`DatabaseMigrations` 禁用了无条件的 `baselineOnMigrate`，遇到非空但未纳入版本管理的库会拒绝自动接管，除非显式传入 `--adopt-existing` 并通过 `/db/baseline-columns.properties` 列契约与索引检查。`EmbeddingDimensionStartupCheck` 会在启动期校验 `rag.vector.dimension` 与默认模型、`t_knowledge_vector.embedding` 和 `t_retrieval_patch.embedding` 物理定义一致，当前为 `1024` 维，配置不匹配直接阻断启动。

## 拦截器链与认证上下文

HTTP 请求进入业务 Controller 前，依次经过上传限流过滤器与认证上下文拦截器：

1. **`KnowledgeUploadFilter`（`Order = HIGHEST_PRECEDENCE + 20`）**：仅拦截 `POST /knowledge-base/{id}/docs/upload`，在 Servlet 解析 `multipart` 文件流之前向 Redis 申请 `documind:kb:upload:permits` 可续期信号量，超限直接返回 `429`。
2. **`SaInterceptor`（`SaTokenConfig`）**：拦截除 `/auth/**`、`/error`、`/health/live` 外的所有路径。内部先对 `DispatcherType.ASYNC`（SSE 流式异步分发阶段）和 `OPTIONS`（CORS 预检请求）直接放行，其余请求执行 `StpUtil.checkLogin()`，登录态数据由 `sa-token-redis-template` 托管在 Redis。
3. **`UserContextInterceptor`**：紧跟在 `SaInterceptor` 之后执行，从 `StpUtil.getLoginIdAsString()` 查出当前用户并写入 `UserContext`（`LoginUser`），供下层 Service 直接读取操作者 ID 和用户名；在 `afterCompletion` 中清理线程上下文，防止 Tomcat 线程复用串号。

[登录服务](../../backend/documind-L1-identity/src/main/java/com/documind/identity/service/impl/AuthServiceImpl.java)先检查登录失败次数。验证成功后，遇到旧格式密码会先锁定用户行并重新核验，再升级存储格式，避免并发登录覆盖新密码。登录态由 Sa-Token 维护，`SaTokenStpInterfaceImpl` 提供角色和权限。

## REST API 路由总览

所有接口统一挂载在 `/api/documind`（`server.servlet.context-path`）下，按业务模块与 Controller 划分如下：

| 业务域 | Controller | 核心路径与方法 | 鉴权说明 |
| --- | --- | --- | --- |
| 认证与用户 | `AuthController` | `POST /auth/login`、`POST /auth/logout` | `/auth/**` 放行 |
| 认证与用户 | `UserController` | `GET/PUT /user/me`、`PUT /user/preferences`、`PUT /user/password`、`GET/POST /users`、`PUT/DELETE /users/{id}` | 需登录；用户管理需管理员 |
| 知识库 | `KnowledgeBaseController` | `GET/POST /knowledge-base`、`GET/PUT/DELETE /knowledge-base/{kb-id}`、`GET /knowledge-base/chunk-strategies` | 需登录 |
| 文档管理 | `KnowledgeDocumentController` | `POST /knowledge-base/{kb-id}/docs/upload`、`GET /knowledge-base/{kb-id}/docs`、`GET/PUT/DELETE /knowledge-base/docs/{docId}`、`POST /knowledge-base/docs/{doc-id}/chunk`、`POST /knowledge-base/docs/{docId}/parse`、`GET /knowledge-base/docs/{docId}/preview`、`POST /knowledge-base/docs/{docId}/chunk-preview`、`GET /knowledge-base/docs/{docId}/file` | 上传先过 `KnowledgeUploadFilter` 并发信号量 |
| 处理与配额 | `DocumentProcessingController` | `GET /knowledge-base/docs/{id}/processing`、`GET /knowledge-base/docs/{id}/processing/tasks`、`POST /knowledge-base/docs/{id}/cancel-processing`、`GET/PUT /knowledge-base/storage-quota` | 管理员 |
| 切片管理 | `KnowledgeChunkController` | `GET/POST /knowledge-base/docs/{doc-id}/chunks`、`PUT/DELETE /knowledge-base/docs/{doc-id}/chunks/{chunk-id}`、`PATCH .../enable` | 需登录 |
| 数据源同步 | `KnowledgeDataSourceController` | `GET/POST /knowledge-base/{kbId}/data-sources`、`PUT/DELETE .../data-sources/{id}`、`POST .../sync`、`GET .../runs` | 管理员 |
| RAG 问答 | `RagChatController` | `GET /rag/knowledge-bases`、`POST /rag/v3/chat`（SSE）、`GET /rag/v3/resume`、`POST /rag/v3/stop` | 需登录；SSE 异步阶段放行 |
| 会话与附件 | `ConversationController` | `GET/POST /conversations`、`GET .../messages`、`PUT/DELETE /conversations/{conversationId}` | 需登录 |
| 会话与附件 | `ChatAttachmentController` | `POST /chat/attachments`、`DELETE /chat/attachments/{id}`、`GET /chat/attachments/{id}/extraction` | 需登录 |
| 溯源与反馈 | `DocumentSourceController` | `GET /sources/docs/{id}/pages/{page}` | 需登录 |
| 消息历史反馈 | `ConversationController`、`DashboardController` | 会话与仪表盘查询返回已保存的历史投票 | 本人会话或管理员仪表盘 |
| 受控资源 | `ResourceController` | `GET /resources/{handle}/content` | 登录后按归属校验 |
| 运维控制台 | `DashboardController` | `GET /admin/dashboard/{overview,performance,feedback,trends}` | 管理员 |
| 运维控制台 | `SettingsController` | `GET/PUT /admin/system/settings`、`POST .../discard`、`POST .../apply` | 管理员，应用配置需要托管启动 |
| 运维控制台 | `SystemRuntimeController` | `GET /admin/system`、`GET /admin/system/health`、`GET /health/live` | `/admin/system*` 需 `admin` 角色；`/health/live` 放行 |
| 审计与设置 | `BizChangeLogController` | `GET /biz-change-logs`、`GET /biz-change-logs/{id}`、`GET .../policy`、`GET .../export` | 管理员 |
| 审计与设置 | `ConsoleSettingsController` | `GET /rag/settings` | 管理员 |
| 头像 | `AvatarController` | `POST /user/avatar`、`DELETE /user/avatar` | 需登录 |
| 术语与反馈学习 | `QueryTermMappingController` | `GET/POST /mappings`、`PUT/DELETE /mappings/{id}` | 管理员 |
| 术语与反馈学习 | `RetrievalFeedbackController` | `POST /rag/retrieval-feedback/{kb}/{learn,proposals,replay}`、`POST .../proposals/{id}/embedding`、`PUT .../proposals/{id}` | 管理员 |
| Trace 追踪 | `RagTraceController` | `GET /rag/traces/runs`、`GET /rag/traces/runs/{traceId}`、`GET /rag/traces/runs/{traceId}/nodes` | 管理员 |

## 模型与存储抽象层（documind-L1-repository）

`documind-L1-repository` 屏蔽了所有外部 AI 模型协议、向量数据库与对象存储差异，上层模块只面向统一接口编程：

| 抽象能力 | 核心接口 / 类 | 底层实现与职责 |
| --- | --- | --- |
| 对话与视觉模型 | `ChatClient` / `ConfiguredChatClient` | `OpenAiCompatibleChatAdapter` 基于 OkHttp3 + Gson 对接 OpenAI 兼容协议，支持同步调用、SSE 流式回调与 `Call.cancel()` 主动中断；自动解析 `resource://` 图片引用为多模态输入 |
| 向量模型 | `EmbeddingService` / `ChunkEmbeddingService` | `RoutingEmbeddingService` 结合 `EmbeddingModelRegistry` 按模型名路由到对应客户端（`OpenAiEmbeddingClient` 或 `OllamaEmbeddingClient`）。`ChunkEmbeddingService` 提供批量切片向量化 |
| 重排与多跳判别 | `ConfiguredReranker` / `JevDecisionClient` | `ConfiguredReranker` 调用外部 Cross-Encoder Rerank API；`JevDecisionClient` 在多跳检索时携带先验已获证据对候选做上下文判别打分 |
| 向量仓储 | `VectorStoreService` / `VectorStoreAdmin` | `PgVectorStoreService` 通过 jOOQ `DSLContext` 批量写入 `t_knowledge_vector`（`?::jsonb` 与 `?::vector` 绑定），强制校验同知识库 `embedding_model_signature` 一致 |
| 对象存储与受控资源 | `ObjectStorageClient` / `FileStorageService` / `ResourceCatalog` | `S3ObjectStorageClientImpl` 基于 AWS S3 SDK v2 对接 RustFS/MinIO；`ResourceCatalog` 为解析图片和对话附件分配 `resource://<22位句柄>` 并管理所有权与过期清理 |

## 持久层设计（jOOQ 3.19.27）

全后端数据访问统一通过 jOOQ `DSLContext` 与 Flyway 迁移生成的强类型 Schema（`com.documind.jooq.Tables`）完成：

- **Schema 生成与绑定**：`documind-L0-foundation` 提供 `-Pjooq-codegen` Maven Profile，基于 `documind-L4-app/src/main/resources/db/migration/` 生成强类型表与记录定义；
- **全局方言与 Schema 策略**：`JooqConfig` 固定 `SQLDialect.POSTGRES` 并开启 `Settings().withRenderSchema(false)`，由 PostgreSQL `search_path` 决定目标 Schema，适配多 Schema 隔离测试；
- **PostgreSQL 扩展适配**：`JooqPgSupport` 封装了 `JSONB`、`TIMESTAMPTZ`、`vector` 类型转换、`<=>` 余弦距离及 ParadeDB `@@@` BM25 检索条件；
- **统一分页模型**：`com.documind.foundation.database.PageResult<T>` 承载分页结果（`records`、`total`、`size`、`current`、`pages`），并提供 `.map(...)` 转换方法；
- **边界约束**：`scripts/check-persistence-boundaries.py` 静态禁止引入 MyBatis/MyBatis-Plus、`JdbcTemplate`、`*Mapper.xml`、Controller 层直接注入 `DSLContext` 以及 `SELECT *`。

## 领域模型与核心表总览

建库和升级都以 [Flyway 迁移](../../backend/documind-L4-app/src/main/resources/db/migration/)为准。`V1` 仅定义基线，后续迁移包含[问答 ID 号段序列](../../backend/documind-L4-app/src/main/resources/db/migration/V23__rag_id_blocks.sql)和[两张向量表的维度调整](../../backend/documind-L4-app/src/main/resources/db/migration/V24__bge_m3_vector_dimensions.sql)。排查表结构差异时，先核对目标库的 `flyway_schema_history`，再查对应的迁移文件。

```mermaid
erDiagram
    t_user ||--o{ t_conversation : "owns"
    t_user ||--o{ t_knowledge_base : "creates"
    t_knowledge_base ||--o{ t_knowledge_data_source : "syncs"
    t_knowledge_base ||--o{ t_knowledge_document : "contains"
    t_knowledge_base ||--o{ t_knowledge_vector : "collection_name"
    t_knowledge_document ||--o{ t_knowledge_document_extraction : "parses"
    t_knowledge_document ||--o{ t_knowledge_chunk : "splits"
    t_knowledge_chunk ||--o| t_knowledge_vector : "embeds"
    t_conversation ||--o{ t_message : "has"
    t_conversation ||--o{ t_chat_task : "runs"
    t_message ||--o{ t_message_feedback : "receives"
    t_rag_trace_run ||--o{ t_rag_trace_node : "records"
```

核心表按业务域划分如下：

| 业务域 | 核心表 / 实体 | 说明 |
| --- | --- | --- |
| 知识库与数据源 | `t_knowledge_base`、`t_knowledge_data_source`、`t_knowledge_data_source_run` | 知识库配置（Embedding 模型、集合名 `collection_name`、检索与增强配置）、外部数据源及同步运行记录 |
| 文档与版本治理 | `t_knowledge_document`、`t_knowledge_document_extraction`、`t_document_index_allocation` | 文档元数据、`chunk_version` 与已发布版本 `published_parse_version`、解析结果独立缓存、存储配额预留账本 |
| 分块与向量 | `t_knowledge_chunk`、`t_knowledge_vector` | 父子切片正文、`published` 蓝绿标记、码点偏移与 `source_locators`；`vector(1024)` 单表向量索引 |
| 异步阶段与任务 | `t_knowledge_document_chunk_log`、`t_document_processing_stage`、`t_document_image_task`、`t_document_postprocess`、`t_document_enrichment_task` | 文档分块日志与截止时间、各阶段明细、图片增强 Outbox、后处理编排与原子增强子任务 |
| RAG 会话与反馈 | `t_conversation`、`t_message`、`t_chat_task`、`t_chat_attachment`、`t_message_feedback`、`t_query_term_mapping`、`t_retrieval_patch` | 会话与多轮摘要、消息与来源引用、问答任务状态、对话附件、点踩反馈、术语归一化映射及检索补丁 |
| 系统、用户与追踪 | `t_user`、`t_stored_resource`、`t_biz_change_log`、`t_rag_trace_run`、`t_rag_trace_node` | 用户表、受控资源目录、操作审计表、RAG 全链路追踪主表与各阶段节点表 |

## 错误处理与统一响应

所有 REST 接口统一返回 `Result<T>`（由 `Results.success(...)` / `Results.failure(...)` 构造），错误码定义在 `BaseErrorCode` 中，遵循三段式分类：

- **`A` 类（客户端错误）**：如 `A000001` 参数或业务校验失败、`A000401` 未登录、`A000403` 权限不足，对应异常类 `ClientException`、`UnauthenticatedException`；
- **`B` 类（服务端执行错误）**：如内部状态异常、超时或解析失败，对应 `ServiceException`；
- **`C` 类（第三方/下游服务错误）**：对应 `RemoteException`。

`GlobalExceptionHandler`（`@RestControllerAdvice`）拦截 Controller 抛出的 `AbstractException`、Spring 参数校验异常 `MethodArgumentNotValidException`、文件大小超限异常及 Sa-Token `NotLoginException` / `NotRoleException`，转换为标准 `Result` 结构返回，避免堆栈直接暴露给前端。

## 审计日志与全链路追踪

系统记录两类可观测数据：

1. **业务操作审计**　`bizlog-sdk` 捕获带注解的变更操作。有活动事务且已开启事务同步时，[审计服务](../../backend/documind-L1-repository/src/main/java/com/documind/repository/audit/service/impl/BizChangeLogRecordService.java)等待事务结束，再用独立事务写入 `t_biz_change_log`。业务回滚时将记录标记为失败，清除变更后快照和差异。`AuditRetentionJob` 启用后分批删除超过保留期的记录。
2. **RAG 全链路追踪**：每次问答在 `RagChatService` 内创建一个 `RagTraceRecorder.TraceSession`，按阶段记录 `HISTORY`、`REWRITE`、`RETRIEVAL`、`PROMPT`、`LLM_PROVIDER` 的输入参数、耗时和候选召回诊断（`RetrievalDiagnostics`），落库到 `t_rag_trace_run` 和 `t_rag_trace_node`，供控制台按任务或链路 ID 查阅历史。管理端检索回放另按当前配置重跑。

---

下一篇 [《文档入库流程》](./03-document-pipeline.md) 将展开从文档上传、gRPC 解析、块感知父子分块、200 块分窗向量化与蓝绿发布，到图片增强与后处理扇出的完整实现。
