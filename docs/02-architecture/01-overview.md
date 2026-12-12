# 总体架构

DocuMind 由 React 前端、Java 主服务和 Python 文档解析服务组成，用 PostgreSQL（ParadeDB）同时保存业务数据、向量与全文索引，通过 RocketMQ 与数据库任务表驱动异步入库。Redis、RustFS 对象存储以及外部模型服务按需配合，负责会话锁、并发限流、文件存储与模型推理。

## 系统组成

DocuMind 采用“前端 + Java 主服务 + Python 解析服务”的三进程核心架构，搭配 PostgreSQL、Redis、RocketMQ 和 RustFS 四个基础设施组件；其余高阶组件（增强解析、多跳判别）按需启用。

### 核心服务（默认启动）

| 服务 | 镜像 / 构建 | 端口 | 职责 |
| --- | --- | --- | --- |
| `documind-L4-app` | `maven:3.9-eclipse-temurin-17` / `eclipse-temurin:17-jre-jammy` | `9090`（前缀 `/api/documind`） | Java 主后端：REST API、SSE 问答、入库与 RAG 编排、MQ 消费和定时巡检 |
| `frontend` | `documind-frontend:latest`（NGINX + React 产物） | 开发 `5173` / 生产 `3080:80` | Web 界面；生产环境由 NGINX 托管静态文件，并把 `/api` 代理给主后端 |
| `docreader` | `documind/docreader:3`（Python 3.12+） | `50051` | 文档解析微服务（gRPC）：负责 PDF、Word、Excel、PPT、HTML、EPUB 与 OCR |
| `postgres` | `paradedb/paradedb:latest-pg16` | `5432` | 主数据库：自带 `pgvector` 和 `pg_search`（BM25），同时存业务表、向量和全文索引 |
| `redis` | `redis:7-alpine` | `6379` | Sa-Token 登录态共享、登录防爆破限流、上传并发信号量、S3 建桶锁与仪表盘缓存 |
| `rocketmq` | `apache/rocketmq:5.3.2`（含 Dashboard `2.1.0`） | `9876` / `10911` / `8080` / `8082` | 异步派发文档分块、图片增强、知识库清理和用户反馈事件 |
| `rustfs` | `rustfs/rustfs:1.0.0-alpha.72` | API `9000` / 控制台 `9001` | S3 兼容对象存储，分 3 个桶：`documind-sources`（原始文档）、`documind-assets`（公有媒体）、`documind-resources`（受控图片资产与对话附件） |

### 可选与外部扩展组件

| 组件 / 服务 | 配置开关 / 位置 | 用途 |
| --- | --- | --- |
| 增强解析服务 | `rag.document.parsing.enhanced.*`（默认 `mineru` / `PaddleOCR-VL-1.6`） | 外部高精度版面分析与 OCR 服务，通过 HTTP 接口补充或替代内置 `docreader` |
| JEV 上下文判别重排 | `JevDecisionClient`（`documind-L1-repository`） | 多跳问答时，把首轮已查到的证据作为上下文，对二跳候选做判别式打分 |
| 外部模型服务 | `OpenAiCompatibleChatAdapter`、`OllamaEmbeddingClient`、`ConfiguredReranker` | 对接 OpenAI 兼容 Chat/VLM、Ollama Embedding 与 Cross-Encoder Rerank 模型 |

> **说明：ParadeDB（PG16）单库选型权衡**
>
> DocuMind 默认使用 ParadeDB（PG16）同时承载业务表、向量索引与全文索引，主要基于以下工程考虑：
> 1. **蓝绿发布原子性**：文档重跑分块时，新切片写入、向量写入、旧版本清理和 `published_parse_version` 切换均在同一 PostgreSQL 事务内完成（见 `KnowledgeDocumentIndexWriter.publish()`），避免跨库写入出现状态不一致。
> 2. **治理规则实时过滤**：检索 SQL 可直接 `JOIN` 业务表，实时过滤禁用文档、已删除文档及未在生效期（`effective_from`/`effective_to`）内的文档，无需向外部搜索引擎同步业务状态。
> 3. **部署与运维收敛**：单库同时提供 ACID 事务、HNSW 向量检索（`pgvector`）与 BM25 全文检索（`pg_search`），减少跨库同步链路；当语料规模进一步扩大时，再考虑读写分离或独立向量检索拆分。

## 技术栈清单

| 层 | 技术 | 版本 / 说明 |
| --- | --- | --- |
| 后端语言 | Java | Java 17 |
| Web 框架 | Spring Boot | `3.5.7` |
| 数据访问 | jOOQ `3.19.27` | 基于 Flyway `V1`–`V22` 生成强类型 Schema（`com.documind.jooq.Tables`），统一承担 CRUD、分页、`?::jsonb`/`?::vector`/BM25 检索与状态机更新 |
| 数据库迁移 | Flyway | `V1`–`V22` 增量 SQL（`documind-L4-app/src/main/resources/db/migration/`） |
| 认证鉴权 | Sa-Token | `1.45.0` |
| 分布式锁与线程上下文 | Redisson + TTL | Redisson `4.0.0`（并发信号量、S3 锁、缓存）；Alibaba `transmittable-thread-local` `2.14.5`（跨线程池传用户上下文） |
| 消息队列 | Apache RocketMQ | `rocketmq-spring-boot-starter` `2.3.5`（对应 RocketMQ `5.3.2`） |
| 对象存储 | AWS S3 SDK v2 | `2.40.2`（对接 RustFS / MinIO / S3） |
| RPC 通信 | gRPC + Protobuf | `grpc.version=1.85.0`、`protobuf.version=4.33.2`（调用 Python `docreader`） |
| HTTP 客户端与序列化 | OkHttp3 + Gson + Jackson | OkHttp `4.12.0` + Gson `2.10.1` 适配外部模型协议；Jackson 处理 JSONB 与 Trace |
| 审计与文档 | bizlog-sdk + SpringDoc | `bizlog-sdk` `3.0.6` 记操作审计；`springdoc` `2.5.0` 提供 Swagger UI |
| 文档解析服务 | Python + grpcio | Python `>=3.12`，集成 `pypdfium2`、`python-docx`、`markitdown`、`openpyxl`、`trafilatura`、`ebooklib` |
| 前端 | React + TypeScript + Vite | React `18.3.1`、TS `5.5.4`、Vite `5.4.3`、Tailwind CSS `3.4`、Radix UI、Zustand `4.5.5`、`@antv/g6` |

## 进程间通信方式

| 链路 | 协议 | 说明 |
| --- | --- | --- |
| 浏览器 → NGINX → `L4-app` | HTTP / HTTPS（REST + SSE） | 开发期 Vite 代理 `/api`；问答通过 `SseEmitter` 推送 `meta` / `progress` / `message` / `sources` / `finish` |
| `L4-app` → `docreader` | gRPC（`:50051`） | 接口定义在 `backend/docreader/proto/docreader.proto`；支持 TLS 与 API-Key，`DocumentExtractor` 有界线程池调用并做 `300s` 超时控制 |
| `L4-app` → `postgres` | PostgreSQL Wire（HikariCP） | 关系表、`pgvector`、`pg_search` 共用连接池，支持同事务提交与回滚 |
| `L4-app` ↔ `redis` | RESP | Sa-Token 会话存取、登录限流计数、Redisson 上传并发信号量/锁与仪表盘缓存 |
| `L4-app` ↔ `rocketmq` | Remoting / 事务消息 | 知识库清理使用事务消息 + 本地状态回查；分块消费关闭自动重试（`maxReconsumeTimes=0`），改由数据库状态机防重与超时恢复 |
| `L4-app` → `rustfs` | S3 API v2 | 通过 `S3ObjectStorageClientImpl` 与 `ResourceCatalog` 读写原始文档、公有媒体和受控资源 |
| `L4-app` → 外部模型服务 | HTTPS（OkHttp3 / SSE） | 统一走 `L1-repository`；外部模型调用绝不包在数据库事务里，防止慢请求占满数据库连接池 |

## 总体架构图

```mermaid
graph LR
    subgraph Clients["客户端"]
        Browser["浏览器 (React 18 + Vite 5)"]
    end

    subgraph Edge["接入层"]
        FE["NGINX / Vite Dev Server"]
    end

    subgraph App["主后端: documind-L4-app (:9090)"]
        direction TB
        L4["L4-app: 启动入口 / 仪表盘 / 审计 / 探活"]
        L3["L3-rag: 改写 / 混合检索 / 多跳 Agent / Trace / 术语"]
        L2["L2-kb: 知识库 / 入库状态机 / 图片与后处理 / 检索 SQL"]
        L1["L1-doc / L1-identity / L1-repository"]
        L0["L0-foundation: 异常 / 上下文 / MQ 封装"]
        L4 --> L3 --> L2 --> L1 --> L0
    end

    subgraph Infra["基础设施"]
        DR["docreader (:50051)<br/>Python gRPC 解析"]
        PG[("ParadeDB PG16 (:5432)<br/>业务表 + pgvector + BM25")]
        RD[("Redis 7 (:6379)<br/>Sa-Token + 限流 / 锁 / 缓存")]
        MQ["RocketMQ 5.3.2<br/>分块 / 图片 / 清理 / 反馈"]
        S3[("RustFS S3 (:9000)<br/>sources / assets / resources")]
    end

    subgraph Ext["外部模型与扩展"]
        LLM["LLM / VLM / Rerank / JEV"]
        EMB["Embedding (Ollama / OpenAI)"]
        ENH["可选: MinerU"]
    end

    Browser -->|"REST / SSE"| FE
    FE -->|"代理 /api/documind"| App
    App -->|"gRPC"| DR
    App -->|"JDBC"| PG
    App -->|"RESP"| RD
    App -->|"MQ"| MQ
    App -->|"S3 API"| S3
    App -->|"HTTPS / SSE"| LLM
    App -->|"HTTP"| EMB
    App -.->|"按需 HTTP"| ENH
```

## 典型请求链路

### 文档上传与蓝绿入库

文档入库的核心思路是**“先暂存、再向量化、最后原子切换”**：耗时的解析和向量计算全在事务外完成，只有最终切换版本号和清理旧数据时才进短事务，避免长事务锁表。

```mermaid
sequenceDiagram
    autonumber
    participant U as 浏览器
    participant C as "L2 Service"
    participant S3 as "RustFS (S3)"
    participant PG as "ParadeDB (PG16)"
    participant MQ as "RocketMQ"
    participant W as "ChunkConsumer (L2)"
    participant DR as "docreader (gRPC)"
    participant EMB as "Embedding 模型"

    U->>C: POST 上传文档 + 分块配置
    C->>S3: 上传源文件 (计算 SHA-256)
    C->>PG: 写入 t_knowledge_document (status=running, chunk_version=V)
    C->>MQ: 发送 KnowledgeDocumentChunkEvent
    C-->>U: 立即返回任务 ID (前端轮询阶段进度)

    MQ->>W: 投递消息 (maxReconsumeTimes=0)
    W->>PG: claim(docId, V) 乐观锁认领
    W->>DR: gRPC 解析复杂文档 (纯文本走 simple 引擎)
    DR-->>W: Markdown + 图片资产 + sourceBlocks 码点偏移
    W->>W: 块感知父子分块 (保护表格与代码块)

    W->>PG: 写入暂存切片 (published=FALSE) + 预扣存储配额
    loop 每 200 个 text 切片一批
        W->>PG: 比对上一版本 embedding_input_sha256，复用未变向量
        W->>EMB: 仅对未命中切片计算向量
        W->>PG: 写入 t_knowledge_vector
    end

    W->>PG: 事务内原子发布: published=TRUE, 切版本号, 删旧切片与旧向量
    W->>PG: 写入图片任务 Outbox (t_document_image_task)
    W->>MQ: 派发图片 OCR / Caption 任务
    Note over W,PG: 图片任务全部结束后，自动扇出摘要 / 标签 / 问题生成任务
```

### 多跳 RAG 检索与流式问答

问答请求进入 `RagChatService` 后，先过 `Semaphore` 并发准入与全局超时定时器，再按 6 步推进：

1. **加载历史**：读取近期对话与摘要；如果历史太长，异步触发增量摘要压缩。
2. **归一化与改写**：先替换口语/专有术语；再调一次大模型做**意图分流**（闲聊/总结/纯附件直接回答，只有 `kb_search` 才查库）和**问题结构分类**（单跳 `single`、并列拆分子问题 `parallel`、链式第一跳 `bridge`）。
3. **混合检索与精排**：对目标知识库并发跑 **pgvector 向量**、**BM25/FTS（大语料做高 IDF 词裁剪，低召回做扩展）**、**实体**和**反馈补丁**召回；用加权 RRF 融合后送入 **JEV** 或 **Cross-Encoder** 重排，再做阶梯阈值/悬崖裁剪、父切片折叠和 **DPP/MMR** 去冗余。
4. **多跳 Agent 补查（可选）**：非高置信单跳时，由 `MinimalAgentOrchestrator`（`search` 摘要 + `read` 并行精读 + 早停熔断）或 `AgenticRetrievalOrchestrator`（Gate 评估补查）补齐缺失跳数。
5. **上下文防注入组装**：按预算二分裁剪证据并转义放入 `<contexts>` XML 标签，支持按生效时间重排，按 `STRICT` / `HYBRID_LABELED` / `OPEN` 规则约束回答。
6. **流式输出与追踪**：通过 `SseEmitter` 实时推 `meta`、`progress`、`message`、`sources`（带原文定位 `sourceLocators`）和 `finish`；全过程指标由 `RagTraceRecorder` 落库。

## 代码仓库与 L0–L4 分层导览

### 顶层目录导览

| 目录 | 职责 |
| --- | --- |
| `backend/` | Java 17 Maven 多模块主后端（`documind-L0` ~ `L4`）与 Python `docreader/` 服务 |
| `frontend/` | React 18 + TypeScript + Vite 5 前端工程及浏览器测试脚本 |
| `docker/` | 各中间件与服务的 `docker-compose.yml` 及 `images.lock.json` |
| `scripts/` | 辅助脚本，如持久化边界检查（`check-persistence-boundaries.py`）、反馈回放评估、备份等 |
| `presentation/` | 项目架构演示文稿（`documind-interview-deck.html`） |
| `docs/` | 系统文档目录（含本套 `02-architecture/` 文档） |

### L0–L4 模块分层与依赖方向

后端拆成 7 个 Maven 模块，依赖严格单向向下，配合 `scripts/check-persistence-boundaries.py` 防止上层越权访问底层表或实现类：

```mermaid
flowchart BT
    L0["documind-L0-foundation<br/>异常 / 上下文 / MQ 封装 / 文件格式"]
    L1R["documind-L1-repository<br/>模型协议 / Embedding / Rerank / pgvector / S3"]
    L1D["documind-L1-doc<br/>文档解析路由 / 自适应分块 / 溯源对齐"]
    L1I["documind-L1-identity<br/>Sa-Token 认证 / 用户与权限"]
    L2["documind-L2-kb<br/>知识库 / 入库状态机 / 图片与后处理 / 混合检索"]
    L3["documind-L3-rag<br/>改写 / RRF+Rerank / 多跳 Agent / Trace / 术语"]
    L4["documind-L4-app<br/>启动入口 / Flyway V1–V22 / 仪表盘 / 审计 / 探活"]

    L1R --> L0
    L1D --> L0
    L1I --> L0
    L2 --> L1R
    L2 --> L1D
    L2 --> L1I
    L3 --> L2
    L3 --> L1R
    L3 --> L1I
    L4 --> L3
    L4 --> L2
    L4 --> L1I
    L4 --> L1R
```

---

下一篇 [《Java 后端设计》](./02-backend-design.md) 将深入 `L0–L4` 模块内部，拆解依赖边界检查、Flyway 数据库演进、Sa-Token 认证上下文、`L1-repository` 模型/存储抽象以及 `RagTrace` 可观测实现。
