# DocuMind 系统架构

DocuMind 是一款基于 **RAG（检索增强生成）** 的知识库问答系统，采用前后端分离架构、DDD 领域分层思想与基于事件的异步处理体系。

---

## 一、 系统总体架构全景

系统逻辑划分为客户端展示、接入与控制、核心业务编排、数据存储与基础设施、外部大模型服务五大层次：

```mermaid
flowchart TB
    subgraph LayerClient["① 客户端接入层 (Presentation)"]
        UI["Web SPA 前端<br/>React 18 + TS + Vite + Tailwind + shadcn/ui"]
    end

    subgraph LayerGateway["② 接入控制与会话 (Gateway & Session)"]
        AuthGuard["Sa-Token 鉴权与安全上下文 (UserContext)"]
        Transport["HTTP REST API / SSE 打字机流式通道"]
    end

    subgraph LayerApp["③ 核心业务编排层 (Application Engines)"]
        direction TB
        subgraph RAGCore["RAG 检索问答引擎 (L3)"]
            Router["用户指定知识库范围"]
            Retrieval["多路召回 (向量、全文和历史实体)"]
            RRF["RRF 排名融合与上下文重排"]
            Prompt["结构化 Prompt 组装"]
            StreamEngine["SSE 流式编排与推送"]
        end

        subgraph KBCore["知识库与文档引擎 (L2)"]
            DocParser["多格式文档解析 (L1-doc)"]
            Chunker["规则分块与清洗"]
            TaskMgr["任务调度与生命周期 (L2-kb)"]
        end

        subgraph ManageCore["控制台与管理服务 (L4)"]
            ConfigMgr["系统配置与诊断"]
            AuditMgr["业务变更审计与差异记录"]
        end
    end

    subgraph LayerData["④ 数据持久与中间件层 (Data & Middleware)"]
        PG[("PostgreSQL 16<br/>核心业务数据与元数据")]
        VectorDB[("pgvector 扩展<br/>768 维 HNSW 向量索引")]
        Redis[("Redis<br/>分布式登录态与并发锁")]
        RustFS[("RustFS / S3<br/>对象存储 (文档/头像)")]
        RocketMQ[["RocketMQ<br/>异步解耦与任务消息中枢"]]
    end

    subgraph LayerModel["⑤ AI 基础模型服务 (Model Services)"]
        ChatModel["Chat Completions LLM<br/>大语言模型 (OpenAI 兼容协议)"]
        EmbedModel["Embedding 向量模型<br/>768 维文本向量服务"]
    end

    %% 客户端与接入
    UI -->|HTTP / SSE| Transport
    Transport --> AuthGuard
    AuthGuard --> RAGCore
    AuthGuard --> KBCore
    AuthGuard --> ManageCore

    %% RAG 内部数据流
    Router --> Retrieval --> RRF --> Prompt --> StreamEngine

    %% RAG 与存储/模型通信
    Retrieval --> VectorDB
    Retrieval --> PG
    Retrieval --> EmbedModel
    StreamEngine --> ChatModel
    AuthGuard --> Redis
    AuthGuard --> PG

    %% 知识摄取流
    KBCore --> RustFS
    KBCore --> RocketMQ
    RocketMQ --> DocParser
    DocParser --> Chunker
    Chunker --> EmbedModel
    Chunker --> VectorDB
    Chunker -.-> Neo4j

    %% 管理与审计
    ManageCore --> PG
    ManageCore --> RocketMQ
```

---

## 二、 后端分层架构与依赖边界

后端代码严格实施 **单向向下依赖** 规则，各层职责边界清晰，禁止跨层反向调用与平级循环依赖：

```mermaid
flowchart TD
    subgraph L5["L5 应用启动与装配层 (documind-L5-app)"]
        App["Spring Boot 引导启动 / Flyway 结构迁移 / 运维诊断 CLI"]
    end

    subgraph L4["L4 运营管理层 (documind-L4-console)"]
        Console["系统监控 / 运行诊断 / 变更审计 / 样例问题 / 资产回收"]
    end

    subgraph L3["L3 问答与检索编排层 (documind-L3-rag)"]
        RAG["会话生命周期 / 知识库范围校验 / Prompt 组装 / SSE 推流 / 异步反馈"]
    end

    subgraph L2["L2 知识库领域层 (documind-L2-kb)"]
        KB["知识库 / 文档生命周期 / 分块任务管理 / 调度租约 / 文件清理"]
    end

    subgraph L1["L1 领域基础设施与技术适配层"]
        Identity["documind-L1-identity<br/>账号认证 / 权限拦截 / 用户偏好"]
        Doc["documind-L1-doc<br/>MIME 检测 / 文档解析 / 分块算法"]
        Repository["documind-L1-repository<br/>S3 适配器 / pgvector 客户端 / ChatClient 协议网关"]
    end

    subgraph L0["L0 通用公共基础设施层 (documind-L0-foundation)"]
        Foundation["公共统一响应 / 全局异常 / UserContext 线程上下文 / 事务消息基础支持"]
    end

    L5 --> Console
    L5 --> RAG
    L5 --> KB
    L5 --> Identity

    Console --> KB
    Console --> Repository

    RAG --> KB
    RAG --> Repository

    KB --> Doc
    KB --> Repository

    Identity --> Foundation
    Doc --> Foundation
    Repository --> Foundation
```

---

### 数据访问约定

Controller 处理权限和 HTTP 请求，Service 管理业务、缓存和事务，调度 Job 发起任务。持久化操作通过 Mapper 或存储适配器执行。简单查询使用 MyBatis-Plus，业务联表、复杂聚合和动态 SQL 放到 Mapper XML。查询显式声明返回列，用 `#{...}` 绑定参数，动态排序使用固定 SQL 分支。pgvector 批量写入和空间管理在 `repository.vector.pg` 适配器内使用 Spring JDBC。

`python3 scripts/check-persistence-boundaries.py` 检查直接引入 Spring JDBC、通配投影、Mapper XML 文本替换和 `.last()` 字符串拼接。产品 CI 使用隔离的 PostgreSQL 与 pgvector 执行定向查询回归。

## 三、 核心业务数据流转

### 1. RAG 在线问答全链路流

从用户提问到流式打字机响应的完整端到端数据流转：

```mermaid
flowchart LR
    Q["用户发起提问<br/>(POST /rag/v3/chat)"] --> Auth["鉴权与会话校验<br/>(绑定 UserContext)"]
    Auth --> Router["用户指定知识库范围<br/>(校验所选知识库)"]

    subgraph MultiRecall["多路并行检索与融合"]
        Router --> VSearch["pgvector 向量检索<br/>(余弦相似度 Top-K)"]
        Router --> KSearch["PostgreSQL 全文检索"]
        Router -.-> ESearch["PostgreSQL 历史实体索引"]
        VSearch --> Fusion["RRF 排名融合算法<br/>(Reciprocal Rank Fusion)"]
        KSearch --> Fusion
        ESearch -.-> Fusion
    end

    Fusion --> PromptBuild["上下文与证据拼接<br/>(历史摘要 + 证据溯源快照)"]
    PromptBuild --> LLMStream["调用外部 LLM<br/>(ChatClient 协议适配)"]
    LLMStream --> SSEOutput["SSE 渐进式推流<br/>(进度 / 正文 / 引用来源)"]
    SSEOutput --> AsyncEvent["异步事件解耦<br/>(RocketMQ 审计与反馈处理)"]
```

### 2. 知识库摄取与构建流水线

文档从上传、解析切分到向量入库的异步解耦流水线：

```mermaid
flowchart LR
    Upload["用户上传文档"] --> StoreObj["持久化到 RustFS 私有桶"]
    StoreObj --> CreateTask["创建知识摄取任务<br/>(DB 状态置为 PENDING)"]
    CreateTask --> Enqueue["投递至 RocketMQ 任务队列"]

    subgraph AsyncWorker["异步后台消费处理"]
        Enqueue --> Consume["Worker 消费任务<br/>(状态置为 RUNNING)"]
        Consume --> Parse["多格式解析 (L1-doc)<br/>PDF / DOCX / TXT / Excel"]
        Parse --> Chunk["语义规则分块 (Chunking)"]
        Chunk --> Vectorize["调用 Embedding 服务<br/>(生成 768 维向量)"]
    end

    Vectorize --> BatchSave[("PostgreSQL 事务写入<br/>• 分块正文与元数据<br/>• pgvector 向量索引")]
    BatchSave --> Done["更新任务状态为 SUCCESS"]
```

#### 知识库数据源

管理员从目标知识库的「文档管理 → 数据源」添加网址列表或 RSS / Atom 订阅。
设置为仅手动同步或按固定间隔运行。首次保存即提交同步，可在同步记录查看新增、更新、跳过和失败数量。

一次同步只处理该数据源的文档。新增 URL 走文档上传与异步入库，已导入的 URL 复用变更检测和刷新流程。未变化的内容直接跳过。RSS / Atom 每次处理最多 50 个文章链接。移除数据源或订阅条目滚动过期时保留已导入文档。

同步记录里的新增数表示已受理的入库任务。解析和索引结果在文档的「入库进度」中查看。

单独上传的 URL 文档可以在该文档的「更多 → URL 刷新记录」查看每次刷新结果。
管理员可在「系统配置 → 索引存储」查看索引占用、任务预留和调整配额。

### 3. 会话认证与访问控制流

无状态 REST API 与分布式 Session 的鉴权校验时序：

```mermaid
sequenceDiagram
    autonumber
    actor Client as 浏览器端
    participant Gateway as Sa-Token 拦截器
    participant Identity as L1-identity 模块
    participant Redis as Redis (Session 存储)
    participant DB as PostgreSQL (用户表)

    Client->>Identity: 登录请求 (username, password)
    Identity->>DB: 验证用户凭证 (BCrypt 密码比对)
    Identity->>Redis: 创建分布式会话并生成 Token
    Identity-->>Client: 返回 Token (客户端持久化保存)

    Client->>Gateway: 业务请求 (请求头携带 Authorization Token)
    Gateway->>Redis: 校验 Token 真实性与时效性
    Gateway->>DB: 查询当前账号角色并注入 UserContext 上下文
    Gateway-->>Client: 鉴权通过，执行业务并响应结果
```

### 4. 知识库定时刷新与文件版本回收流

针对外部数据源的周期性变动，通过分布式租约、预切分暂存与事务原子切换，保证检索服务无中断并回收失效对象：

```mermaid
flowchart TD
    Cron["定时调度器触发 / 手工触发刷新"] --> Lease["抢占分布式调度租约<br/>(lock_token + deadline 租期锁)"]
    Lease --> CheckRemote["探测目标源文件<br/>(对比 ETag / Last-Modified / 内容 Hash)"]
    CheckRemote -->|内容无变更| Skip["记录执行日志，结束"]
    CheckRemote -->|检测到内容更新| TempUpload["预上传新版至 RustFS 临时候选区<br/>(登记 t_knowledge_file_cleanup)"]
    TempUpload --> ReChunk["触发后台异步重切分与向量化"]
    ReChunk -->|生成成功| AtomicSwap["事务级原子替换<br/>• 发布新版文档正文与 768 维向量<br/>• 旧文件标记为待清理状态"]
    AtomicSwap --> GCWorker["后台 GC 清理 Worker 领取任务"]
    GCWorker --> DeleteOldS3["从 RustFS 私有桶物理清理淘汰旧对象"]
```

### 5. 业务变更审计与消息反馈异步流

管理操作审计（AOP + 事务监听）与用户评价反馈（RocketMQ 削峰）的异步解耦流：

```mermaid
flowchart LR
    subgraph AuditBranch["业务变更审计流"]
        Op["管理员操作业务对象<br/>(增/删/改/启停)"] --> Snap["AOP 抓取变更前后数据快照"]
        Snap --> Diff["计算 JSON Diff 差异并脱敏<br/>(过滤密码、向量与私密字段)"]
        Diff --> CommitCheck{"主业务事务<br/>是否成功 Commit？"}
        CommitCheck -->|成功| SaveAudit[("写入 t_biz_change_log<br/>(支持防注入 CSV 导出)")]
        CommitCheck -->|回滚| DropAudit["丢弃审计记录，不记假成功"]
    end

    subgraph FeedbackBranch["消息反馈异步流"]
        Vote["用户对消息点赞 / 点踩 / 取消"] --> MQPub["投递反馈事件至 RocketMQ<br/>(携带服务端 event_version)"]
        MQPub --> MQSub["消费者按版本号幂等消费"]
        MQSub --> UpsertFeedback[("更新 t_message_feedback<br/>(取消操作写墓碑，与会话删除共用锁)")]
    end
```

### 6. 显式选库与问答模式

用户可以选择最多六个就绪的知识库。后端在创建问答任务前校验选择范围；无知识库、无附件且未开启直接对话时拒绝请求。

```mermaid
flowchart TD
    Input["用户提问"] --> Scope{"本轮问答范围"}
    Scope -->|选择知识库| Normalize["术语归一化"]
    Normalize --> Rewrite["结合会话历史改写查询"]
    Rewrite --> Retrieval["只在所选库内检索与融合"]
    Retrieval --> Answer["用检索证据和本轮附件回答"]
    Scope -->|只上传附件| Attachments["按会话历史和附件回答"]
    Scope -->|直接对话| Direct["按会话历史回答"]
```

检索结果为空时，本轮有附件则按附件回答。检索追踪节点记录实际使用的知识库 ID 和证据数量。历史意图树数据仍保存在 `t_intent_node`。
