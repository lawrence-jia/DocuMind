# 文档入库流程（Document Ingestion Pipeline）

文档通过文件上传、URL / 数据源同步或手动触发重新处理进入系统。服务端先将原始文件写入对象存储，再通过 RocketMQ 半事务消息触发异步流水线，依次完成格式解析、块感知父子分块、200 块分窗向量化与蓝绿发布，最后扇出图片多模态增强与摘要/标签/问题生成等后处理任务。

## 总体架构

DocuMind 的文档入库采用 **“RocketMQ 半事务触发 + 数据库阶段状态机 + 蓝绿原子发布”** 架构。HTTP 接口仅负责校验、暂存文件与投递任务，所有耗时解析、向量化与大模型富化均在异步消费者和任务工作池中完成。

```mermaid
flowchart TD
    subgraph Entry["入口层 (KnowledgeDocumentController)"]
        A1["POST /docs/upload<br/>(文件上传 / URL 导入)"]
        A2["KnowledgeDataSource<br/>(定时数据源同步)"]
        A3["POST /docs/{docId}/chunk<br/>(手动分块)"]
    end

    subgraph Prepare["暂存与半事务投递 (KnowledgeDocumentServiceImpl)"]
        B1["KnowledgeUploadFilter<br/>(Redisson 上传并发信号量)"]
        B2["fileCleanup.stageUpload<br/>暂存 documind-sources"]
        B3["RocketMQ 半事务消息<br/>knowledge-document-chunk_topic"]
        B4["localTx: 锁 KB + 同库 Hash 去重<br/>+ 插入文档 & chunk_log(pending)"]
    end

    subgraph Pipeline["核心入库流水线 (KnowledgeDocumentChunkConsumer)"]
        C1["DocumentExtractor<br/>simple / builtin / enhanced(gRPC)"]
        C2["extractionService 缓存解析结果<br/>图片转存 documind-resources"]
        C3["DocumentChunkingService<br/>(WeKnoraSplitter 块感知父子分块)"]
        C4["KnowledgeDocumentIndexWriter<br/>200 块分窗 Embedding + SHA256 向量复用"]
        C5["单事务蓝绿发布<br/>published=true & 推进 parse_version"]
    end

    subgraph Fanout["多模态与后处理扇出"]
        D1["ImageEnrichmentService<br/>t_document_image_task Outbox → MQ<br/>生成 image_ocr / image_caption 子块"]
        D2["DocumentPostprocessingService<br/>t_document_enrichment_task<br/>summary / autotag / question(每批20块)"]
    end

    A1 --> B1 --> B2 --> B3
    A2 --> B2
    A3 --> B3
    B3 --> B4 --> C1 --> C2 --> C3 --> C4 --> C5
    C5 --> D1
    C5 --> D2
```

## 入口层与半事务投递

文件上传与导入集中在 `KnowledgeDocumentServiceImpl.upload()`，关键步骤如下：

1. **上传限流与参数前置校验**：`KnowledgeUploadFilter` 在解析 `multipart` 流之前向 Redis 申请 `documind:kb:upload:permits` 信号量（超限直接 `429`）；进入 Service 后先校验知识库 `ready` 状态、来源类型与切分/解析参数，提前拒绝非法配置。
2. **暂存与真实类型探测**：调用 `fileCleanup.stageUpload` 申请对象键，将文件流式写入 S3 私有桶 `documind-sources`（`resolveStoredFile` 同步计算内容 SHA-256 并探测真实 MIME/文件类型）；若后续事务失败，`catch` 块立即调用 `fileCleanup.retire` 清理孤立文件。
3. **RocketMQ 半事务投递**：通过 `messageQueueProducer.sendInTransaction` 向 `knowledge-document-chunk_topic` 发送任务事件，并在本地事务内执行：
   - 对所属知识库行加 `FOR UPDATE` 锁，与知识库删除及模型切换操作互斥；
   - 若未指定 `supersedesDocId`，校验同知识库下是否存在 `active` 同名且同 `fileHash` 的文件；
   - 写入 `t_knowledge_document`（初始 `status=pending`）、更新调度状态、确认文件生效（`fileCleanup.published`）并调用 `taskService.accept(event)` 写入待执行分块日志。
4. **手动分块（`chunk`）**也用于失败后重试。上传和手动分块共用任务事件的准备、投递和受理逻辑。解析配置与文件内容匹配时复用已缓存的提取结果。

## 文档解析路由（DocumentExtractor）

`documind-L1-doc` 中的 `DocumentExtractor` 负责将原始文件转换为规范化 Markdown 文本与源码锚点：

| 解析引擎 | 适用场景与底层实现 |
| --- | --- |
| `simple` | Java 进程内解析纯文本、Markdown、CSV、JSON 等文本格式 |
| `builtin` | 通过 `ReadUpload` gRPC 调用 Python DocReader（默认 `:50051`），处理 PDF、扫描件与 Office 文档等，并返回来源定位信息 |
| `enhanced` | 通过 HTTP 调用配置的 MinerU 或 PaddleOCR-VL，提取复杂版面、表格和公式 |

解析流水线包含以下关键处理：

- **统一规范化与校验**：`ExtractionNormalizer` 清理异常空白与控制字符后，`validate()` 校验文本非空与有效字符占比，阻断空文档或严重乱码进入分块；
- **解析资产与缓存**：解析提取出的内嵌图片由 `ResourceCatalog` 写入 `documind-resources` 独立私有桶并替换为 `resource://<22位句柄>` 引用；解析全文、页码/源码索引持久化到 `t_knowledge_document_extraction`，处理任务可复用仍匹配的解析缓存；
- **超时与隔离**：解析调用在有界线程池中执行，受任务截止时间约束，避免单份异常大文件拖垮整个消费线程池。

### 附件归属与资源回收

知识库中的图片和聊天附件都通过 [ResourceCatalog](../../backend/documind-L1-repository/src/main/java/com/documind/repository/resource/ResourceCatalog.java) 管理。`t_stored_resource` 记录物理对象，`t_resource_binding` 记录谁仍在使用它。排查某张图片为什么还占空间时，按句柄查绑定和到期时间。

- 发送消息时，[ChatAttachmentService](../../backend/documind-L3-rag/src/main/java/com/documind/rag/attachment/ChatAttachmentService.java) 按 ID 排序加锁，核对所有者、就绪状态、有效期和发送记录，再按用户选择的顺序绑定。一次最多发送 5 个不同附件，聊天图片总计最多 20 MB。发送后图片解除临时到期限制，文档保留到期时间。
- 资源超过宽限期后，清理任务锁定目录记录并复查有效绑定数。无人引用才标记为 `deleting`，在事务外删除对象。删除失败保留该状态，后续任务可以重试。

## 块感知父子分块

分块由 `documind-L1-doc` 中的 `DocumentChunkingService` 封装，由 `AdaptiveSplitter` 调用 `WeKnoraSplitter` 执行结构分块。入库任务和 `/chunk-preview` 共用同一个 Spring Bean 解析配置、生成切片。

### 策略与自适应降级链

分块策略可选 `auto`、`heading`、`heuristic` 和 `recursive`。长度和原文位置以 Unicode 码点计数。

```mermaid
flowchart LR
    T["输入规范化文本"] --> P{"策略是否为 AUTO?"}
    P -- "是" --> PR["文本画像 profile(text)<br/>统计标题密度/启发式标记/换页符"]
    PR --> C["生成候选链<br/>(heading → heuristic → 递归兜底)"]
    P -- "否" --> D["按指定策略切分，必要时递归兜底"]
    C --> R["按链逐级试切分"]
    D --> R
    R --> V{"validate()<br/>块长是否超标(>2x)?"}
    V -- "通过" --> OUT["输出最终切片"]
    V -- "不通过" --> NEXT["记录 Rejection 并降级下一级"]
    NEXT --> R
```

- **`AUTO` 画像规则**。标题数量至少为 3、占比超过 0.5% 且主层级明确时优先尝试 `heading`。启发式段落标记至少为 5，或存在换页符、章节标记时加入 `heuristic`。链尾使用基于分隔符的递归切分，诊断字段仍用 `legacy` 标识该阶段。显式选择递归切分时，API 策略值为 `recursive`。
- **严格标题边界保护**：开启 `strictHeadingBoundary` 且命中 `heading` 策略时，若因受保护块（表格/代码块）导致局部超长，允许保留 `heading` 切分结果以维持完整的章节 `context_header`。

### 保护区域与表格续行

递归分块器先标记 Markdown 代码块、行内代码、数学公式、链接、图片引用和 Markdown 表格行，再切分其间的文本。超过 7500 码点的受保护片段优先沿换行或空格拆开。表格跨块时，分块器在长度允许的情况下补上表头和分隔行，供检索使用。切片原文与来源范围仍从规范化文档取值。

### 父子层级构建

当启用父子分块（`enableParentChild = true`，默认 `parentChunkSize = 4096`、`childChunkSize = 384`，子块重叠为 `childChunkSize / 5`）时：

```mermaid
flowchart TD
    DOC["完整文档"] --> PP["父块切分 (parentPass, 默认 4096 码点)"]
    PP --> P1["父块 P1"]
    PP --> P2["父块 P2"]
    P1 --> CP1["子块切分 (childPass, 默认 384 码点, 重叠 76)"]
    CP1 --> R{"子块数量 > 1<br/>或内容 != 父块?"}
    R -- "是" --> KEEP["保留 P1 (chunk_type=parent_text)<br/>子块 (chunk_type=text) 绑定 parent_chunk_id"]
    R -- "否" --> FLAT["不生成冗余父块<br/>仅保留独立 text 子块 (parentIndex=-1)"]
```

- **上下文与源码定位**：`KnowledgeDocumentServiceImpl.prepareChunks()` 借助 `SourceIndex` 为每个父子分块计算精确的 `start_offset`、`end_offset` 与 `source_locators`（页码/段落锚点），同时写入 `context_header`（合并父子标题路径）与 `context_body`，并串联相邻块的前后指针（`pre_chunk_id` / `next_chunk_id`）。

### 验证切分边界

[固定样本](../../backend/documind-L1-doc/src/test/resources/chunking/weknora-parity.json)来自 WeKnora 的 Go 分块器，参考提交为 `cbdcebabf48c5ee2d6868b370326aa8341703f62`。[对照测试](../../backend/documind-L1-doc/src/test/java/com/documind/doc/chunk/blockaware/WeKnoraParityTest.java)读取 133 组输入及预期结果，日常运行只需要 Java 和 Maven。在仓库根目录执行以下命令。

```sh
mvn -f backend/pom.xml test -pl documind-L1-doc -am -Dtest=WeKnoraParityTest -Dsurefire.failIfNoSpecifiedTests=false
```

修改分块器时，重点检查跨块表头、长代码段、中英文混排、重叠边界和父子块的原文偏移。只有更新参考实现时才需要用 [Go 样本生成脚本](../../scripts/generate-weknora-chunk-fixtures.py)重新生成对照数据。这个测试的覆盖范围止于切分行为，端到端效果另见 [DM200](../../evaluation/README.md)。

## 分窗向量化与蓝绿发布

`KnowledgeDocumentIndexWriter` 负责将切片写入 `t_knowledge_chunk` 与 `t_knowledge_vector`，核心目标是**低内存占用、可复用、零脏读**：

```mermaid
sequenceDiagram
    participant W as KnowledgeDocumentIndexWriter
    participant PG as PostgreSQL (chunks & vectors)
    participant EMB as ChunkEmbeddingService

    W->>PG: stageChunks 暂存未发布切片并预留配额
    W->>PG: 查询同文档旧版本向量 (previousVectorSources)
    loop 每 200 个切片一个窗口 (INDEX_WINDOW_SIZE=200)
        W->>W: 计算 embedding_input_sha256
        alt 命中同模型签名旧向量
            W->>PG: copyVectors 直接复制已有向量
        else 未命中缓存
            W->>EMB: 事务外批量调用 Embedding 模型
            W->>PG: 写入 t_knowledge_vector
        end
    end
    W->>PG: 同一事务发布新版本并更新 published_parse_version 与 chunk_count<br/>删除上次发布的分块及向量
```

- **仅对可检索子块建向量**：`parent_text` 父块只存文本用于检索命中后的上下文展开，不写入 `t_knowledge_vector`，减少向量存储膨胀与检索噪声。
- **200 块分窗（`INDEX_WINDOW_SIZE = 200`）**：将大文档切分为每批 200 个分块的窗口依次处理，且 Embedding HTTP 调用全部在数据库事务之外执行，避免长事务占用 HikariCP 连接。
- **SHA-256 向量复用**：为每个切片计算 `embedding_input_sha256`，并校验知识库 `embedding_model_signature` 一致；若文档仅做局部修改或重跑分块，未变化的切片直接通过 `copyVectors` 复用已有向量。
- **蓝绿隔离与超时兜底**：写入期间所有新切片标记为 `published = false`，检索查询严格过滤 `published = true`，线上问答不受影响；全部窗口落库后在单事务内原子切换版本并释放旧版配额。处理异常时回滚暂存版本，巡检通过 `recoverStaged()` 回收遗留数据。200 是写入窗口大小，本机模型请求另受每批 64 条和 64,000 字符的限制。

## 图片增强与后处理扇出

文档核心分块蓝绿发布完成后，异步扇出两类富化链路（均不阻塞主检索可用性）：

### 图片多模态增强（ImageEnrichmentService）

1. 主流程扫描新发布切片中的 `resource://` 图片句柄，将待处理记录写入 `t_document_image_task`（Outbox 模式）并投递 RocketMQ `knowledge-image-enrichment_topic`。
2. 异步消费者调用 VLM 模型生成图片的 OCR 文字与语义描述，分别构造 `image_ocr` 与 `image_caption` 子分块（绑定原 `parent_chunk_id` 或锚定分块），向量化后以 `published = true` 追加到同一版本中。

### 文档后处理（DocumentPostprocessingService）

基于 `t_document_postprocess` 与 `t_document_enrichment_task` 原子任务表，按知识库配置扇出以下异步任务：

| 后处理类型 | 说明与批处理策略 |
| --- | --- |
| `summary` | 基于文档内容生成全文摘要并写回 `t_knowledge_document.summary` |
| `autotag` | 抽取文档标签并写入 `t_knowledge_tag` / `t_document_tag` |
| `question` | 按 `QUESTION_BATCH_SIZE = 20` 个分块分批调用 LLM 生成假设性问题，辅助语义召回 |

## 状态追踪、取消与超时治理

- **细粒度阶段状态机（`IngestionStages`）**：维护 `t_document_processing_stage`（记录 `extract`、`chunk`、`index`、`image`、`postprocess` 等阶段状态与耗时），每次状态更新前均校验当前任务的 `task_version` 是否仍为最新有效版本（`stopAttempt` / `discardCandidate`），防止已被用户取消或新版本覆盖的旧任务回写脏状态。
- **取消与删除互斥**：调用 `POST /docs/{id}/cancel-processing` 或删除文档时，系统立即推进/终止任务版本并标记取消原因；消费端在每个阶段边界检查终止信号，命中后立即中止并清理候选数据。
- **不依赖 MQ 盲目重试**：`KnowledgeDocumentChunkConsumer` 配置 `maxReconsumeTimes = 0`（消费异常不触发 RocketMQ 自动无限重投），任务有效期由提交时计算的 `deadline` 控制，超时任务由定时巡检统一标记失败并清理残留，确保系统在异常情况下状态收敛可控。

## 实现参考

| 能力模块 | 核心源码路径 |
| --- | --- |
| 上传、重跑与分块入口 | `documind-L2-kb/.../controller/KnowledgeDocumentController.java`、`.../service/impl/KnowledgeDocumentServiceImpl.java` |
| 上传并发限流过滤器 | `documind-L2-kb/.../filter/KnowledgeUploadFilter.java` |
| 解析路由与规范化 | `documind-L1-doc/.../parser/DocumentExtractor.java`、`ExtractionNormalizer.java`、`SourceIndex.java` |
| 块感知父子分块 | `documind-L1-doc/.../chunking/`（`DocumentChunkingService`、`AdaptiveSplitter`、`WeKnoraSplitter`、`WeKnoraLegacy`） |
| MQ 消费与事务回查 | `documind-L2-kb/.../mq/KnowledgeDocumentChunkConsumer.java`、`KnowledgeDocumentChunkTransactionChecker.java` |
| 分窗向量化与蓝绿发布 | `documind-L2-kb/.../service/impl/KnowledgeDocumentIndexWriter.java`、`.../ingestion/IndexStorageLedger.java` |
| 阶段状态机与取消治理 | `documind-L2-kb/.../ingestion/IngestionStages.java`、`.../service/impl/KnowledgeDocumentTaskService.java` |
| 图片多模态与后处理 | `documind-L2-kb/.../multimodal/ImageEnrichmentService.java`、`.../service/impl/DocumentPostprocessingService.java` |

---

下一篇 [《检索问答全流程》](./04-rag-pipeline.md) 将深入介绍查询归一化与改写、pgvector 混合检索与 BM25/IDF 裁剪、`JevDecisionClient` 重排，以及证据判定、按需规划、工具循环和跨节点 SSE 续传。
