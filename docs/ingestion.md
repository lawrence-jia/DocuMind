# 文档入库与异步处理

在管理中心打开「知识库」，选中一个库后进入文档列表。上传接口返回成功表示任务已受理。判断能否检索时，还要检查发布版本、文档和分块的启停状态、生命周期及生效时间。以下路径均省略 `/api/documind`。

## 建库与资料来源

- [KnowledgeBaseServiceImpl](../backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/KnowledgeBaseServiceImpl.java) 将名称中的连续空白归一化，名称限 1 到 128 个 Unicode 码点。集合标识匹配 `[a-z0-9][a-z0-9_]{0,63}`，删除后仍不可复用。知识库初始化从 `initializing` 转到 `ready` 或 `failed`。失败时先检查 `initError`。
- 启用向量检索需要 `embeddingModel`。管理端从 `GET /rag/settings` 读取候选，筛选已启用、配置了服务地址且维度匹配的模型。仅用关键词时可以省略模型。已有分块、向量或正在处理文档时，后端会限制切换模型。当前部署使用 1024 维向量，检查逻辑见 [EmbeddingModelRegistry](../backend/documind-L1-repository/src/main/java/com/documind/repository/embedding/EmbeddingModelRegistry.java)。
- 在文档页上传文件，或通过「数据源」登记网页列表和 RSS / Atom 订阅。[KnowledgeDataSourceService](../backend/documind-L2-kb/src/main/java/com/documind/kb/datasource/KnowledgeDataSourceService.java) 在创建后即排队首次同步。网页列表最多 50 个地址，订阅只接受 1 个。`intervalMinutes` 可为 0、15、60、360、1440，0 表示手动同步。暂停定时同步不会撤回已导入的文档。

## 从上传到发布

```mermaid
sequenceDiagram
    participant U as 管理端
    participant A as 文档服务
    participant M as RocketMQ
    participant W as 分块消费者
    participant D as PostgreSQL
    U->>A: 上传文件与解析选项
    A->>A: 校验格式并保存原件
    A->>M: 发送分块事务消息
    A->>D: 本地事务登记文档、任务版本和日志
    A->>M: 提交消息
    A-->>U: 返回文档 ID 与处理状态
    M->>W: 投递分块任务
    W->>D: 核对版本并认领
    W->>W: 解析与分块
    W->>D: 暂存未发布分块
    loop 分窗构建索引
        W->>W: 复用合格向量或在事务外计算
        W->>D: 写入本窗口结果
    end
    W->>D: 复核任务，切换发布版本
    opt 启用文档增强
        W->>D: 登记图片及后处理任务
    end
```

1. **受理。** `POST /knowledge-base/{kbId}/docs/upload` 接受 multipart 表单。前端发送 `file`、`sourceType=file`、`parserEngine` 和 `chunkStrategy`。[KnowledgeUploadFilter](../backend/documind-L2-kb/src/main/java/com/documind/kb/web/KnowledgeUploadFilter.java) 在上传入口限流。[KnowledgeDocumentTaskService](../backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/KnowledgeDocumentTaskService.java) 锁定文档，核对启用状态和递增的任务版本。文档显示 `running` 时，对应日志可仍为 `pending`，消费者认领后才转为 `running`。
2. **解析。** `GET /knowledge-base/docs/parsing-capabilities` 返回各引擎的 `available`、`file_types` 和自动路由 `rules`。[DocumentExtractor](../backend/documind-L1-doc/src/main/java/com/documind/doc/parser/DocumentExtractor.java) 优先应用格式规则，未指定规则时文本走进程内 `simple`，其他格式默认走 `builtin` 的 [DocReader](../backend/docreader/README.md)。`enhanced` 需要单独配置外部解析服务。OCR 取决于输入与解析选项，图片增强另有开关。
3. **切分。** [DocumentChunkingService](../backend/documind-L1-doc/src/main/java/com/documind/doc/chunk/blockaware/DocumentChunkingService.java) 支持 `auto`、`heading`、`heuristic` 和 `recursive`。保护表格与代码等结构，保留原文偏移和来源定位。偏移按 Unicode 码点计算。`content` 用于核对原文，`contextHeader` 和 `contextBody` 可提供检索上下文。父子分块默认关闭，启用后父块与子块默认目标分别为 4096 和 384 个码点。
4. **写入。** [KnowledgeDocumentIndexWriter](../backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/KnowledgeDocumentIndexWriter.java) 先暂存未发布的分块，按最多 200 个可索引块分窗处理。启用向量检索时，依据输入哈希、模型和维度等条件复用向量。[本机配置](../deploy/application.yml)另将模型批次限制为 64 条、64000 字符，一个写入窗口可拆成多批。`GET /knowledge-base/storage-quota` 分开报告已用与已预留字节。
5. **发布。** 同一事务中将新版本标记为已发布，更新 `published_parse_version`、配置指纹和源文件信息。重建期间，旧版在仍有效时可继续提供检索。未完成发布的暂存版本不会替代旧版。显式设置 `supersedesDocId` 时，还会检查前后文档并在首次发布时交接，详见 [DocumentSupersession](../backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/DocumentSupersession.java)。

## 后台任务与故障定位

| 现象 | 核对方法 |
| --- | --- |
| 文件已上传，任务未启动 | 按文档 ID 查询 `GET /knowledge-base/docs/{id}/processing`，核对 `version`、`stage` 和 `errorMessage`。对照 [KnowledgeDocumentChunkConsumer](../backend/documind-L2-kb/src/main/java/com/documind/kb/mq/KnowledgeDocumentChunkConsumer.java) 的消息组、主题后缀和对应任务日志。重复投递需通过任务认领检查 |
| 提取结果为空，或表格失去列名 | 在「原文预览」查看 `GET /knowledge-base/docs/{id}/preview` 返回的解析正文。在「切分预览」查看 `POST /knowledge-base/docs/{id}/chunk-preview` 的子块、父块和结构边界。预览不会发布新索引 |
| 发布后仍有待处理项 | 用 `GET /knowledge-base/docs/{id}/processing/tasks?version=…` 查对应版本的任务，再对照文档处理状态中的图片错误。[ImageEnrichmentService](../backend/documind-L2-kb/src/main/java/com/documind/kb/multimodal/ImageEnrichmentService.java) 调度图片任务，[DocumentPostprocessingService](../backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/DocumentPostprocessingService.java) 管理摘要、标签和问题生成。本机部署默认关闭这些增强项。核对任务版本后再判断是否超时 |
| 重建、取消或启停被拒绝 | `POST /knowledge-base/docs/{id}/chunk` 要求文档已启用。`running` 或 `finalizing` 时不能重复提交或切换启停。取消时向 `POST /knowledge-base/docs/{id}/cancel-processing?version=…` 传入当前版本，避免误取消新任务 |
| 网页更新未出现 | 区分 [KnowledgeDataSourceWorker](../backend/documind-L2-kb/src/main/java/com/documind/kb/datasource/KnowledgeDataSourceWorker.java) 的数据源同步记录与 [KnowledgeDocumentScheduleJob](../backend/documind-L2-kb/src/main/java/com/documind/kb/schedule/KnowledgeDocumentScheduleJob.java) 的单文档刷新记录，分别查最近一次执行、锁和截止时间 |
| 删除与存储用量不符 | 删除知识库前须先清空文档。[KnowledgeBaseCleanupConsumer](../backend/documind-L2-kb/src/main/java/com/documind/kb/mq/KnowledgeBaseCleanupConsumer.java) 处理库清理消息，[KnowledgeFileCleanupJob](../backend/documind-L2-kb/src/main/java/com/documind/kb/schedule/KnowledgeFileCleanupJob.java) 和 [ResourceCleanupJob](../backend/documind-L1-repository/src/main/java/com/documind/repository/resource/ResourceCleanupJob.java) 分别处理文件与资源回收。共享资源需检查有效绑定，不能仅凭文件名判断是否可删 |

文档分块、图片增强和知识库清理使用不同的 RocketMQ 主题。任务受理、当前版本和终态以数据库记录为准。定位失败时保留文档 ID、任务版本和阶段，再决定是否重新提交。
