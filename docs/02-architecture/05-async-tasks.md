# 异步任务系统

文档分块入库、知识库物理清理、图片多模态增强、文档后处理、数据源同步以及超时自愈均由异步任务系统驱动。DocuMind 采用 **“RocketMQ 5.3.2 事务/异步消息 + PostgreSQL Outbox 与阶段状态表 + `@Scheduled` 定时巡检”** 的协同架构，在不引入额外队列死信风暴的前提下保证任务状态可追踪、可取消与最终收敛。

## 总体架构：RocketMQ + 数据库任务表协同

DocuMind 将“入口削峰与异步解耦”交给 RocketMQ，而将“幂等去重、版本隔离、租约抢占与超时恢复”收敛到 PostgreSQL 事务与任务表：

```mermaid
flowchart TD
    subgraph Producers["业务触发与事务消息发送"]
        P1["KnowledgeDocumentServiceImpl<br/>(上传/重跑)"]
        P2["KnowledgeBaseServiceImpl<br/>(删除知识库)"]
        P3["ImageEnrichmentService<br/>(图片 Outbox 派发)"]
    end

    subgraph MQ["Apache RocketMQ 5.3.2"]
        T1["knowledge-document-chunk_topic"]
        T2["knowledge-base-cleanup_topic"]
        T3["knowledge-image-enrichment_topic"]
    end

    subgraph Consumers["消费者与独立线程池"]
        C1["KnowledgeDocumentChunkConsumer<br/>(maxReconsumeTimes=0, timeout=60m)"]
        C2["KnowledgeBaseCleanupConsumer"]
        C3["DocumentImageConsumer<br/>(maxReconsumeTimes=0, concurrency=2)"]
    end

    subgraph DB["PostgreSQL 任务表与定时巡检"]
        D1["t_knowledge_document_chunk_log<br/>t_document_processing_stage"]
        D2["t_document_image_task<br/>t_document_postprocess / enrichment_task"]
        D3["t_knowledge_document_schedule<br/>t_knowledge_data_source_run / t_chat_task"]
        S1["@Scheduled 巡检与自愈任务<br/>(15 个定时任务)"]
    end

    P1 -->|"Half-Tx"| T1 --> C1 --> D1
    P2 -->|"Half-Tx"| T2 --> C2
    D2 --> P3 --> T3 --> C3 --> D2
    S1 -.->|"扫描超时 / Outbox 补投 / 清理"| D1
    S1 -.-> D2
    S1 -.-> D3
```

## RocketMQ 事务消息与 Topic 拓扑

### 事务消息通用模板（DelegatingTransactionListener）

文档上传与知识库删除强依赖“本地数据库状态落库”与“MQ 消息可见性”的一致性，系统通过 `RocketMQProducerAdapter.sendInTransaction()` 与 `DelegatingTransactionListener`（`@RocketMQTransactionListener`）实现通用半事务框架：

1. 发送 Half 消息前，向 `localTransactionMap` 注册本次请求的本地事务闭包（`TRANSACTION_CONTEXT_ID`），并在消息头携带 `TRANSACTION_TOPIC`；
2. Broker 确认 Half 消息落盘后回调 `executeLocalTransaction()`，使用 `PROPAGATION_REQUIRES_NEW` 独立事务执行本地写库，避免加入调用方外层未提交事务；
3. 若本地事务超时未决，Broker 按 `TRANSACTION_TOPIC` 路由到对应 `TransactionChecker`（如 `KnowledgeDocumentChunkTransactionChecker`、`KnowledgeBaseCleanupTransactionChecker`）执行 `checkLocalTransaction()`，反查数据库记录返回 `COMMIT` 或 `ROLLBACK`。

### Topic 与消费者清单

所有 Topic 与消费者组均支持 `${unique-name:}` 后缀隔离多环境实例：

| Topic | 消费者 | 消费模式与重试策略 | 核心职责 |
| --- | --- | --- | --- |
| `knowledge-document-chunk_topic` | `KnowledgeDocumentChunkConsumer` | `maxReconsumeTimes = 0`，`consumeTimeout = 60`（分钟） | 触发文档解析、块感知分块与蓝绿发布；失败不依赖 MQ 重投，由任务表截止时间回收 |
| `knowledge-base-cleanup_topic` | `KnowledgeBaseCleanupConsumer` | 默认重试，配合 `KnowledgeBaseCleanupTransactionChecker` | 异步删除知识库对应的 S3 文件目录、`t_knowledge_vector` 向量与解析缓存 |
| `knowledge-image-enrichment_topic` | `DocumentImageConsumer` | `maxReconsumeTimes = 0`，`consumeTimeout = 30`（分钟），`consumeThreadNumber = 2` | 消费 Outbox 图片任务，调用 VLM 生成 `image_ocr` 与 `image_caption` 子分块 |

> 说明：文档分块与图片增强均显式设置 `maxReconsumeTimes = 0`。大文档解析耗时较长，若由 MQ 盲目重投易引发重复消费风暴；未决任务统一由数据库 `chunk_log` 截止时间或 `t_document_image_task` Outbox 扫描机制收敛。

## Redis 在异步与并发控制中的角色

Redis（Redisson `4.0.0` + `sa-token-redis-template`）承担网关级并发准入、分布式协调与短时缓存：

- **上传并发信号量**：`KnowledgeUploadFilter` 在 Servlet 解析 `multipart` 流之前向 Redis 申请 `documind:kb:upload:permits` 可续期信号量，超限直接返回 `429`。
- **对象存储初始化锁**：`StorageInitializer` 在应用启动期通过 Redisson 分布式锁互斥创建 `documind-sources`、`documind-assets`、`documind-resources` 三个 S3 桶。
- **鉴权与防爆破**：Sa-Token 会话状态及 `AuthServiceImpl` 登录失败限流计数托管于 Redis。
- **统计缓存**：`DashboardService` 将全站统计聚合结果写入 Redis 缓存（TTL 60 秒）。

> 说明：文档定时刷新（`t_knowledge_document_schedule`）的并发抢占不依赖 Redis，而是通过 `ScheduleLockManager` 基于数据库行级乐观锁字段 + 守护线程心跳续期（`kb_schedule_lock_heartbeat_`）实现。

## 线程池拓扑与隔离策略

除 RocketMQ 消费线程池外，后台调度与 RAG 异步执行器按业务域物理隔离，防止慢 I/O 互相拖垮：

| Bean 名称 | 所在模块 | 核心 / 最大 / 队列 | 停机与拒绝策略 | 职责 |
| --- | --- | --- | --- | --- |
| `kbRefreshExecutor` | `documind-L2-kb` | `KnowledgeScheduleProperties` 可配 | `waitForTasksToCompleteOnShutdown = false`，等待 `shutdownWaitSeconds` | 定时抓取并刷新启用自动同步的文档 |
| `kbDataSourceExecutor` | `documind-L2-kb` | `1 / 1 / 0` | 同上 | 外部数据源（`KnowledgeDataSourceWorker`）增量同步 |
| `kbCleanupExecutor` | `documind-L2-kb` | `1 / 1 / 0` | 同上 | 过期上传文件与物理清理任务 |
| `kbDocumentEnrichmentExecutor` | `documind-L2-kb` | `2 / 2 / 0` | 同上 | 文档后处理（`summary` / `autotag` / `question`） |
| `ragChatExecutor` | `documind-L3-rag` | `maxConcurrentTasks` / `maxConcurrentTasks` / `maxQueuedTasks` | `AbortPolicy` | RAG 问答主流程与流式生成 |
| `ragChatDeadlines` | `documind-L3-rag` | `ScheduledThreadPoolExecutor(4)` | `destroyMethod = "shutdownNow"` | 问答请求全局超时中断定时器 |
| `ragSummaryExecutor` | `documind-L3-rag` | `2 / 4 / 64` | `AbortPolicy` | 异步生成多轮对话增量摘要 |

## 数据库任务表与生命周期状态机

关键异步流程均在 PostgreSQL 中保留完整状态轨迹，支持幂等认领、版本隔离与并发互斥：

| 表名 | 核心用途 |
| --- | --- |
| `t_knowledge_document_chunk_log` | 记录文档分块任务批次、操作人、截止时间（`deadline`）与终态 |
| `t_document_processing_stage` | 由 `IngestionStages` 维护 `extract`、`chunk`、`index`、`image`、`postprocess` 阶段状态与耗时 |
| `t_document_image_task` | 图片多模态增强 Outbox 表，支持定时补投与失败重试 |
| `t_document_postprocess` / `t_document_enrichment_task` | 文档级后处理编排状态与单批次（20 块）原子增强子任务 |
| `t_knowledge_document_schedule` / `t_knowledge_document_schedule_exec` | 定时更新文档调度配置、乐观锁租约令牌与执行历史 |
| `t_knowledge_data_source` / `t_knowledge_data_source_run` | 数据源同步计划与每次同步运行记录 |
| `t_knowledge_file_cleanup` | 待回收的 S3 对象登记表（上传失败或替换旧文件后异步清理） |
| `t_chat_task` | 在线问答任务状态记录，支持中断与超时回收 |

```mermaid
stateDiagram-v2
    [*] --> pending: 上传/重跑半事务提交
    pending --> running: Consumer claim(docId, chunkVersion)
    running --> completed: 单事务蓝绿发布 + 扇出图片/后处理
    running --> cancelled: 用户取消或删除 (task_version 推进)
    running --> failed: 解析/向量化异常或超过 deadline
    completed --> [*]
    cancelled --> [*]
    failed --> [*]
```

## 定时巡检、自愈与数据留存（@Scheduled 清单）

后端共配置 15 个 `@Scheduled` 后台巡检任务，分别负责 Outbox 派发、死锁/超时自愈、数据源同步与过期资产清理：

| 定时任务类 | 模块 | 调度周期 / 配置项 | 核心职责 |
| --- | --- | --- | --- |
| `ImageEnrichmentService` | `L2-kb` | `fixedDelay = ${rag.document.multimodal.dispatch-delay-ms:5000}` | 扫描 `t_document_image_task` 待派发/超时记录，投递或补偿 MQ |
| `DocumentPostprocessingService`（轮询） | `L2-kb` | `fixedDelay = ${rag.document.enrichment.poll-ms:15000}` | 调度待执行的 `summary` / `autotag` / `question` 原子任务 |
| `DocumentPostprocessingService`（回收） | `L2-kb` | `fixedDelay = 15000` | 回收卡死或超时的后处理租约，推进文档后处理阶段终态 |
| `KnowledgeDocumentScheduleJob`（扫描） | `L2-kb` | `fixedDelay = ${rag.kb.schedule.scan-delay-ms:10000}` | 扫描到期文档调度，通过 `ScheduleLockManager` 抢占执行并刷新 |
| `KnowledgeDocumentScheduleJob`（恢复） | `L2-kb` | `fixedDelay = 60000` | 恢复过期锁定的调度任务 |
| `KnowledgeDataSourceWorker` | `L2-kb` | `fixedDelay = 10000` | 扫描到期的外部数据源，拉取变更并触发文档增量同步 |
| `KnowledgeBaseInitializationJob` | `L2-kb` | `fixedDelay = 60000` | 巡检并推进处于初始化或待就绪状态的知识库 |
| `KnowledgeDocumentIndexWriter` | `L2-kb` | `fixedDelay = ${rag.document.index-cleanup-ms:60000}` | `recoverStaged()` 清理异常中断残留的 `published = false` 暂存切片与配额 |
| `KnowledgeFileCleanupJob` | `L2-kb` | `fixedDelay = ${rag.kb.schedule.cleanup-scan-delay-ms:60000}` | 扫描 `t_knowledge_file_cleanup` 并从 S3 物理删除待回收对象 |
| `KnowledgeLogRetentionJob` | `L2-kb` | `fixedDelay = 86400000` | 每日清理过期的文档调度执行日志 |
| `ResourceCleanupJob` | `L1-repository` | `fixedDelay = ${rag.resources.cleanup-delay-ms:60000}` | 清理已过回收宽限期且无有效绑定的资源 |
| `ChatAttachmentCleanupJob` | `L3-rag` | `fixedDelay = ${rag.resources.cleanup-delay-ms:60000}` | 清理孤立或过期的对话附件与底层资源 |
| `ChatTaskRecoveryJob` | `L3-rag` | `fixedDelay = ${rag.chat.recovery-interval-ms:60000}` | 将超期未结束的 `t_chat_task` 收敛为失败终态 |
| `AuditRetentionJob` | `L4-app` | `cron = ${documind.audit.cleanup-cron:0 17 2 * * *}` | 每日凌晨按保留策略清理过期的 `t_biz_change_log` 审计记录 |
| `AvatarCleanupJob` | `L4-app` | `fixedDelay = ${documind.avatar.cleanup-interval-ms:300000}` | 清理已被替换或孤立的用户头像 S3 对象与资产记录 |

## 任务取消、死信与异常收敛

1. **版本围栏防脏写（Version Fencing）**：每次上传、重跑、取消或删除都会推进文档的 `task_version` / `chunk_version`。`IngestionStages` 在更新 `t_document_processing_stage` 或发布索引前校验版本号是否仍有效，确保被取消或被覆盖的旧消费者无法回写状态。
2. **截止时间兜底**：分块日志在受理时写入 `deadline`；若消费者进程在执行期间崩溃或被强制中断，巡检任务依据 `deadline` 标定失败，随后由 `recoverStaged()` 回收未发布的切片与配额账本。
3. **不丢源文件的失败收敛**：主处理失败时，已入库的旧版本（`published = true`）保持可读，线上问答服务不受影响；仅当全部窗口成功落库并完成单事务切换后，新版本才对外可见。

## 实现参考

| 能力模块 | 核心源码路径 |
| --- | --- |
| RocketMQ 事务消息模板 | `documind-L0-foundation/.../mq/producer/RocketMQProducerAdapter.java`、`DelegatingTransactionListener.java` |
| 分块消费与事务回查 | `documind-L2-kb/.../mq/KnowledgeDocumentChunkConsumer.java`、`KnowledgeDocumentChunkTransactionChecker.java` |
| 知识库清理消费与回查 | `documind-L2-kb/.../mq/KnowledgeBaseCleanupConsumer.java`、`KnowledgeBaseCleanupTransactionChecker.java` |
| 图片增强 Outbox 与消费 | `documind-L2-kb/.../multimodal/ImageEnrichmentService.java`、`.../mq/DocumentImageConsumer.java` |
| 后处理编排与子任务回收 | `documind-L2-kb/.../service/impl/DocumentPostprocessingService.java` |
| 调度锁与定时巡检 | `documind-L2-kb/.../schedule/ScheduleLockManager.java`、`KnowledgeDocumentScheduleJob.java`、`.../config/KnowledgeScheduleExecutorConfiguration.java` |
| 索引暂存清理与文件回收 | `documind-L2-kb/.../service/impl/KnowledgeDocumentIndexWriter.java`、`.../schedule/KnowledgeFileCleanupJob.java` |
| RAG 异步执行与超时回收 | `documind-L3-rag/.../config/RagExecutionConfiguration.java`、`.../schedule/ChatTaskRecoveryJob.java` |
| 审计与头像清理任务 | `documind-L4-app/.../audit/service/AuditRetentionJob.java`、`.../profile/AvatarCleanupJob.java` |
