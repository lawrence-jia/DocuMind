# DocuMind 总体架构

用户在问答工作区提问，管理员在管理中心维护资料、检查检索结果和排查失败任务。两个入口共用 React 19 和 Vite 7 前端。Java 17 主服务负责文档生命周期、检索、模型调用和流式输出。Python DocReader 通过 gRPC 解析 PDF、Office 等文档。

## 流程全图

[16 张项目图解](../diagrams/README.md)按系统架构、知识入库、在线问答、并发与运维、诊断与测评五个主题整理。可以从 [03 文档入库与索引](../diagrams/png/03-ingestion.png)和 [07 检索、补查与回答](../diagrams/png/07-retrieval.png)开始。

## 本机部署

下图使用宿主机端口。`deploy/` 管理本机部署，`docker/` 下的独立组件配置用于隔离开发。端口、构建前提和凭据来源见[部署说明](../../deploy/README.md)。

```mermaid
flowchart LR
    UI["问答 /chat · 管理 /admin<br/>Vite 5181"] -->|"REST / SSE"| APP["Spring Boot 9090<br/>/api/documind"]
    APP -->|"gRPC"| DR["DocReader 50051"]
    APP -->|"jOOQ"| PG[("PostgreSQL 16 · 5433<br/>pgvector / pg_search")]
    APP <--> REDIS[("Redis 6380<br/>会话、限流、SSE 快照")]
    APP <--> MQ["RocketMQ 9876 / 10911<br/>分块、图片与清理任务"]
    APP -->|"S3"| FS[("RustFS 9010<br/>源文件、媒体、受控资源")]
    APP --> GW["模型网关 3425<br/>规划、回答"]
    APP --> JEV["OpenCode Go · Jev 1.16<br/>上下文依赖、证据充分性与必要性判定"]
    APP --> SF["SiliconFlow<br/>向量化、常规重排"]
```

PostgreSQL 同时保存文档版本、分块、向量和全文索引。发布时可以在同一个事务内切换可检索版本，查询时可以核对启停状态和生效时间。代价是入库写入、索引维护和在线检索会竞争同一数据库的资源。检索分别限制候选数和并发，后台入库另外按请求数和 token 数限速。

## 典型请求链路

### 文档上传与蓝绿入库

解析和向量计算在事务外执行。暂存分块、分窗写向量、切换发布版本各使用短事务。下图包括可选的图片和摘要任务，本机默认关闭这些增强功能。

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
    C-->>U: 返回上传结果，前端轮询文档处理进度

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

### 检索与流式问答

1. `ChatTaskService` 在一个事务里创建消息和任务，按用户与请求 ID 去重。数据库限制同一会话只有一条运行中任务。
2. `RetrievalPipeline` 统一线上问答、检索回放和反馈补丁预览。向量和关键词并行召回，按固定顺序融合。证据不足时扩大召回，再按需规划补查、精读片段。
3. `EvidenceBuilder` 按预算生成只读快照。JEV 充分性判断、Agent 决策和 `RagPromptBuilder` 使用当轮同一份正文。最终回答与引用都取自最后的快照。
4. 生成留在执行节点。`ChatTaskCluster` 通过 Redis 协调订阅接管与取消，PostgreSQL 记录任务租约和终态。执行节点离线后，其他节点回收过期任务并尽可能保留部分回答。

## Java 模块依赖

箭头从使用方指向依赖模块。`scripts/check-persistence-boundaries.py` 检查旧持久化框架、控制器直接使用 DSLContext 以及通配符查询。

```mermaid
flowchart BT
    L0["documind-L0-foundation<br/>异常 / 上下文 / MQ 封装 / 文件格式"]
    L1R["documind-L1-repository<br/>模型协议 / Embedding / Rerank / pgvector / S3"]
    L1D["documind-L1-doc<br/>文档解析路由 / 自适应分块 / 溯源对齐"]
    L1I["documind-L1-identity<br/>Sa-Token 认证 / 用户与权限"]
    L2["documind-L2-kb<br/>知识库 / 入库状态机 / 图片与后处理 / 混合检索"]
    L3["documind-L3-rag<br/>改写 / RRF+Rerank / 证据补查 / Trace / 术语"]
    L4["documind-L4-app<br/>启动入口 / Flyway / 仪表盘 / 审计 / 探活"]

    L1R --> L0
    L1D --> L0
    L1I --> L0
    L2 --> L1R
    L2 --> L1D
    L2 --> L0
    L3 --> L0
    L3 --> L2
    L3 --> L1R
    L3 --> L1I
    L4 --> L0
    L4 --> L3
    L4 --> L2
    L4 --> L1I
    L4 --> L1R
```

## 阅读路径

[前端与角色入口](../../frontend/README.md) · [Java 后端设计](02-backend-design.md) · [文档入库](03-document-pipeline.md) · [检索与任务生命周期](04-rag-pipeline.md) · [异步任务](05-async-tasks.md)

[双实例验证与批处理测试](../优化.md) · [DM200 质量测评](../../evaluation/README.md)
