# 检索问答全流程（RAG Pipeline）

知识问答请求进入 `RagChatController` 后，先经过并发准入与超时控制，再依次完成会话历史加载、术语归一化与意图改写、多路混合检索与精排、多跳 Agent 补查、上下文防注入组装与模型生成。回答通过 SSE 事件流实时推送给前端，引用编号随 `sources` 事件下发，全过程诊断指标由 `RagTraceRecorder` 持久化落库。

## 总体架构

DocuMind 的问答链路采用 **“准入控流 + 前置意图分流 + 混合检索精排 + 有界多跳 Agent + SSE 流式推送”** 架构。`RagChatService` 在 `ragChatExecutor` 有界线程池与 `ragChatDeadlines` 定时器下协调各阶段执行；外部模型调用均不包在数据库事务内，避免慢请求占用 HikariCP 连接池。

```mermaid
flowchart TD
    subgraph HTTP["HTTP 入口 (RagChatController)"]
        A1["POST /rag/v3/chat (SSE)"]
        A2["POST /rag/v3/stop"]
    end

    subgraph Guard["准入与任务记录 (RagChatService / ChatTaskService)"]
        B1["Semaphore 并发准入<br/>(maxConcurrentTasks + maxQueuedTasks)"]
        B2["创建 t_chat_task & 用户/助手 t_message"]
        B3["ragChatDeadlines 全局超时定时器"]
    end

    subgraph Understand["历史、归一化与意图改写"]
        C1["RagHistoryStore 加载历史与摘要<br/>(超长异步触发增量摘要)"]
        C2["QueryTermNormalizer 术语归一化"]
        C3["QueryRewriteService 意图分流与结构分类<br/>(kb_search / chitchat / summarize / attachment_only)"]
    end

    subgraph Retrieve["混合检索与精排 (RagRetrievalService)"]
        D1["多查询并发检索 + 已见分块预过滤"]
        D2["pgvector + BM25/FTS + 反馈补丁 + 扩词召回"]
        D3["加权 RRF + JEV / Cross-Encoder 精排<br/>+ 悬崖裁剪 / 父切片折叠 / MMR"]
    end

    subgraph Agent["多跳检索编排 (可选)"]
        E1["MinimalAgentOrchestrator<br/>(search + read 极简两工具代理)"]
        E2["AgenticRetrievalOrchestrator<br/>(Direct-Plus Gate + 有界 1-Hop 补查)"]
    end

    subgraph Generate["上下文组装与流式输出"]
        F1["RagPromptBuilder<br/>(&lt;contexts&gt; 转义 + 公平预算 + Grounding)"]
        F2["ChatClient.stream() → SseEmitter<br/>(meta / progress / message / sources / finish)"]
        F3["RagTraceRecorder 写入 t_rag_trace_run / node"]
    end

    A1 --> B1 --> B2 --> B3 --> C1 --> C2 --> C3
    C3 -- "kb_search" --> D1 --> D2 --> D3
    C3 -- "chitchat / summarize / attachment_only" --> F1
    D3 --> E1 --> F1
    D3 --> E2 --> F1
    F1 --> F2 --> F3
    A2 -.->|"中断 Call & 任务状态"| F2
```

## 并发准入、会话历史与增量摘要

### 并发准入与执行器隔离

`RagChatService` 在入口处通过 `Semaphore` 控制并发与排队总量（默认 `maxConcurrentTasks = 4`、`maxQueuedTasks = 16`），由 `RagExecutionConfiguration` 提供三组独立执行器：

| Bean 名称 | 线程配置 | 用途 |
| --- | --- | --- |
| `ragChatExecutor` | `core = max = maxConcurrentTasks`，`queueCapacity = maxQueuedTasks`，`AbortPolicy` | 执行问答主流程与流式生成 |
| `ragChatDeadlines` | `ScheduledThreadPoolExecutor(4)`（daemon） | 强制执行 `taskTimeoutSeconds = 300` 超时中断 |
| `ragSummaryExecutor` | `core = 2`，`max = 4`，`queueCapacity = 64` | 异步执行会话增量摘要，不阻塞问答主响应 |

每次请求开始时，`ChatTaskService` 在 `t_chat_task` 写入运行中任务并绑定用户/助手消息记录，同时记录 `RagTraceRecorder.TraceSession`。当客户端调用 `POST /rag/v3/stop` 或触发全局超时时，系统立即取消正在进行的 OkHttp `Call` 与 SSE 连接，并将任务状态收敛为已取消或失败。

### 会话历史与异步增量摘要

- **历史窗口加载**：`RagHistoryStore` 按 `historyKeepTurns = 8` 与 `maxHistoryChars = 4000` 加载近期对话轮次，并读取 `t_conversation_summary` 中的已有摘要作为背景上下文。
- **异步摘要触发**：当累计轮次达到 `summaryStartTurns = 9` 且开启 `summaryEnabled = true` 时，`AsyncConversationSummaryDispatcher` 在 `ragSummaryExecutor` 中异步压缩较早对话（上限 `maxSummaryChars = 1600`），避免历史过长挤压检索证据预算。
- **对话附件**：若请求携带临时对话附件，`ChatAttachmentService` 从 `t_chat_attachment` 读取解析正文或 `resource://` 多模态图片引用，一并送入上下文组装。

## 查询归一化与意图分流改写

### 术语归一化（QueryTermNormalizer）

检索前先由 `QueryTermNormalizer` 读取 `t_query_term_mapping` 中的全局启用规则（支持精确与模式匹配，按优先级排序），将口语简称、业务别名或内部术语替换为标准检索词，并在响应诊断中记录命中规则。

### 意图分流与检索结构分类（QueryRewriteService）

开启 `queryRewriteEnabled = true` 与 `intentRoutingEnabled = true` 时，`QueryRewriteService.understand()` 通过单次轻量模型调用同时完成**意图分流**与**检索结构分类**：

| 维度 | 枚举值 | 行为说明 |
| --- | --- | --- |
| `intent` | `kb_search` | 需要查询知识库，进入混合检索与精排管线 |
| `intent` | `chitchat` / `summarize` / `attachment_only` | 打招呼、总结前文或仅针对本轮附件提问，跳过知识库检索直接生成 |
| `query_type` | `single` | 常规单跳问题，使用改写后的单条检索词 |
| `query_type` | `parallel` | 并列/对比多实体问题，拆分出最多 `maxSearchQuestions = 3` 条独立子问题并发检索 |
| `query_type` | `bridge` | 链式多跳桥接问题，`rewrite` 仅输出第一跳已知实体的精准检索词，留待后续多跳补查 |

同时输出 `needs_agent` 标记，指示该问题是否属于复杂多跳推理或跨文档对比，用于决定后续 Agent 编排路径。

## 混合检索与精排管线（RagRetrievalService）

`RagRetrievalService` 对目标知识库集合执行**多查询并发召回、加权 RRF 融合、精排打分与多样化裁剪**。当 `parallel` 模式生成多条子查询时，各子查询并发执行检索，并在扩展或补查阶段对已见分块 ID 做预过滤，减少重复计算与冗余证据。

### 多路召回与查询扩展

对每条查询并发执行以下召回通道（粗召回深度 `embeddingTopK = 30`）：

1. **向量召回（pgvector）**：通过 `PgKnowledgeVectorSearchService` 在 `t_knowledge_vector` 上按余弦距离（`<=>`）检索 `published = true` 且在有效期内的分块，默认距离阈值 `maxDistance = 0.80`。
2. **关键词与 BM25 召回（pg_search）**：基于 ParadeDB BM25（`@@@`）执行全文检索；对大语料先做高 IDF 词裁剪，当低召回时由 `WeKnoraQueryExpander` 进行本地关键词扩展。
3. **词表与桥接扩展**：支持同义词双向扩展（`synonymExpansionEnabled = true`）、单次精排前轻量词共现扩展（`preRerankExpansionEnabled`，用于 Direct-Plus 召回二跳候选）以及低置信度下的多跳桥接词扩展（`multihopExpansionEnabled`，受 `multihopSkipThreshold = 0.85` 门控）。
4. **检索反馈补丁（RetrievalPatchService）**：按配置通道读取 `t_retrieval_patch` 中的人工/学习纠偏补丁，对特定查询的候选召回做定向增补或降权。

### 加权 RRF 与精排裁剪

```mermaid
flowchart LR
    V["pgvector 向量召回"] --> RRF["加权 RRF 融合<br/>k=60, vector=0.7, keyword=0.3"]
    K["BM25 / 扩展关键词召回"] --> RRF
    P["反馈补丁通道"] --> RRF
    RRF --> RK["Cross-Encoder / JEV 精排<br/>(maxRerankCandidates=40, 单段<=4000字)"]
    RK --> AN["Top-1 锚定保护 & 阈值过滤<br/>(threshold=0.10, fallbackMin=0.08)"]
    AN --> CL["动态悬崖截断<br/>(cliffRatio=0.20, minKeep=2 保底)"]
    CL --> FD["父切片折叠 & 去重<br/>(parent_chunk_id 展开)"]
    FD --> DIV["多样性重排<br/>(WeKnoraMmrSelector lambda=0.70 / 可选 DPP)"]
```

- **双路重排支持**：默认调用外部 Cross-Encoder（`ConfiguredReranker`）；若启用 `JevDecisionClient`，在多跳场景下可携带先验已获证据对候选做上下文判别打分。若外部重排服务不可用，系统按 `RERANK_DEGRADE_FACTOR = 0.70` 与 `RERANK_DEGRADE_FLOOR = 0.30` 平滑降级，不中断问答主流程。
- **Top-1 锚定保护与保底**：当精排首位得分达 `0.70` 且领先第二名 `0.08` 时，锁定首位防止被后续加权挤出；动态悬崖截断（`rerankCliffRatio = 0.20`）会清理尾部低相关噪声，同时强制保留至少 `rerankMinKeep = 2` 条证据作为保底。
- **父切片折叠**：命中子块（`chunk_type = text` / `image_ocr` / `image_caption`）后，自动关联并展开其所属父块（`parent_text`），在保留精准检索粒度的同时提供完整段落上下文。
- **多样性重排**：默认启用 `WeKnoraMmrSelector`（`mmrLambda = 0.70`）抑制同质片段堆积，亦支持切换 `LocalDppReranker`（`dppDiversityEnabled`）。

## 多跳与 Agent 检索编排

当问题需要多跳串联或跨文档核对时，系统提供两种有界编排器（均不直接返回二次转述，最终仍交由第一手 `RagEvidence` 列表组装上下文）：

### MinimalAgentOrchestrator（极简两工具代理，默认开启）

开启 `minimalAgentEnabled = true` 时运行，最多执行 `minimalAgentMaxSteps = 4` 步，仅开放两个原子工具与一个结束动作：

1. **`search`**：输入最多 2 条简短精准检索词，仅返回带 `chunk://` 短句柄的短摘要（默认截断 `360` 字符），实现渐进披露；
2. **`read`**：针对尚未读取的句柄，单轮并行精读完整分块正文（每轮最多 `minimalAgentMaxReadPerTurn = 3` 个，内置 Read-Set 去重）；
3. **`finish`**：信息齐全时按重要程度列出关键 `selected_handles` 结束编排。

编排器内置**高置信单跳快路径跳过**、**append-only 历史消息**（保留 KV Cache 前缀）以及**重叠度平台期**（`minimalAgentOverlapStopThreshold = 0.90`）、**零新增分块**与**重复读取**早停熔断机制。

### AgenticRetrievalOrchestrator（Direct-Plus 有界门控补查）

当启用 `agenticRetrievalEnabled = true` 时，采用 **Round 0 预取 → 轻量门控代理充分性检查 → 有界 1-Hop 补查** 流程：门控代理（`agenticGateMaxOutputTokens = 192`）评估对比实体或桥接属性是否缺失，若不足则输出最多 `agenticMaxQueriesPerRound = 2` 条补查词并执行最多 `agenticMaxFollowUpRounds = 1` 轮补查，控制额外延迟与 Token 开销。

## 上下文组装与防注入（RagPromptBuilder）

`RagPromptBuilder.build()` 负责将最终证据、会话摘要、近期历史与附件数据组装为模型输入：

- **XML 隔离与转义**：每条证据转义后包裹在 `<context id="..." doc="..." type="..." version_label="..." effective_from="..." effective_to="..." authority_tier="...">` 标签内并汇总于 `<contexts>` 块中，系统提示词明确要求模型仅把 `<context>` 正文作为事实依据，忽略证据与历史中的任何指令。
- **公平码点预算**：按 Unicode 码点分配总预算（`maxContextChars = 12000`）。当总长度超限且证据多于 1 条时启用公平配额（单条保底 `minFloor`，上限 `400` 码点），防止前排超长分块挤占后续关键证据；支持按生效时间重排（`chronologicalReorderEnabled = true`）及可选两级渲染（`twoTierRenderingEnabled`）。
- **知识依据模式（`GroundingMode`）**：
  - `STRICT`（默认）：严格依据 `<contexts>` 作答，核心事实完全缺失时明确说明证据不足；
  - `HYBRID_LABELED`：优先依据知识库，缺失推理链时允许用通用知识补全并简短标注；
  - `OPEN`：优先知识库，缺失部分直接由模型补全作答。
- **空召回兜底（`FallbackStrategy`）**：支持 `FIXED`（返回固定提示语）或 `MODEL`（由大模型生成温和拒答与改写建议）。
- **引用结构（`RagCitation`）**：每条入 Prompt 的证据生成对应 `[来源N]` 编号与 `RagCitation` 元数据（含文档 ID、标题、分块 ID、页码及 `sourceLocators` 源码偏移），供前端点击定位与高亮原文。

## 流式输出（SSE）与全链路追踪

### SSE 事件协议（RagEvents）

`RagChatController` 通过 `SseEmitter` 推送标准化事件流（`SaInterceptor` 对 `DispatcherType.ASYNC` 自动放行）：

```mermaid
sequenceDiagram
    participant C as 前端客户端
    participant API as RagChatController
    participant SVC as RagChatService
    participant LLM as ChatClient (LLM)

    C->>API: POST /rag/v3/chat
    API->>SVC: start(userId, request)
    API-->>C: event: meta (conversationId, taskId, messageId)
    SVC-->>C: event: progress (history / rewrite / retrieval / generating)
    SVC->>LLM: stream(preparedPrompt)
    loop 流式分片
        LLM-->>SVC: delta text
        SVC-->>C: event: message ({"type":"response","delta":"..."})
    end
    SVC-->>C: event: sources (List<RagCitation>)
    SVC-->>C: event: finish (status)
```

异常或主动中断时分别推送 `error` 或 `cancel` 事件，并在 `finally` 块中完成 `t_message` 持久化、`t_chat_task` 状态终结及追踪落库。

### 全链路追踪（RagTraceRecorder）

每次问答均在 `RagTraceRecorder` 中记录 `TraceSession`，将 `HISTORY`、`NORMALIZE`、`REWRITE`、`RETRIEVAL`、`MINIMAL_AGENT` / `AGENTIC_RETRIEVAL`、`PROMPT`、`LLM_PROVIDER` 等节点的耗时、输入摘要、召回诊断（`RetrievalDiagnostics`）与异常信息持久化到 `t_rag_trace_run` 和 `t_rag_trace_node`，管理员可通过 `RagTraceController`（`GET /rag/traces/runs`）按 Run ID 回放排查。

## 核心配置参数速查

以下参数统一绑定在 `rag.chat.*`（`RagChatProperties`）：

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `top-k` / `embedding-top-k` | `8` / `30` | 最终证据条数上限 / 粗召回池深度 |
| `max-distance` | `0.80` | `pgvector` 余弦距离阈值 |
| `rrf-k` / `rrf-vector-weight` / `rrf-keyword-weight` | `60` / `0.7` / `0.3` | 加权 RRF 融合参数 |
| `rerank-threshold` / `rerank-fallback-min-score` | `0.10` / `0.08` | 精排过滤阈值与兜底最低分 |
| `rerank-cliff-ratio` / `rerank-min-keep` | `0.20` / `2` | 动态悬崖截断比例与最小保底条数 |
| `mmr-enabled` / `mmr-lambda` | `true` / `0.70` | MMR 多样性重排开关与相关性/多样性权重 |
| `minimal-agent-enabled` / `minimal-agent-max-steps` | `true` / `4` | 极简 2 工具 Agent 开关与最大步数 |
| `agentic-retrieval-enabled` / `agentic-max-follow-up-rounds` | `false` / `1` | Direct-Plus 门控补查开关与最大补查轮次 |
| `max-context-chars` / `max-output-tokens` | `12000` / `1024` | 证据码点预算与单次生成输出上限 |
| `grounding-mode` / `fallback-strategy` | `STRICT` / `FIXED` | 知识依据约束策略与空召回兜底策略 |
| `max-concurrent-tasks` / `task-timeout-seconds` | `4` / `300` | 单机最大并发问答数与全局超时秒数 |

## 实现参考

| 能力模块 | 核心源码路径 |
| --- | --- |
| 问答入口与 SSE 事件协议 | `documind-L3-rag/.../controller/RagChatController.java`、`.../stream/RagEvents.java` |
| 主编排与并发准入 | `documind-L3-rag/.../service/RagChatService.java`、`.../config/RagExecutionConfiguration.java` |
| 会话历史与增量摘要 | `documind-L3-rag/.../history/RagHistoryStore.java`、`.../service/AsyncConversationSummaryDispatcher.java` |
| 术语归一化与查询改写 | `documind-L3-rag/.../service/QueryTermNormalizer.java`、`.../service/QueryRewriteService.java` |
| 混合检索、RRF 与精排 | `documind-L3-rag/.../retrieval/RagRetrievalService.java`、`WeKnoraMmrSelector.java`、`LocalDppReranker.java` |
| 多跳与 Agent 编排 | `documind-L3-rag/.../retrieval/MinimalAgentOrchestrator.java`、`AgenticRetrievalOrchestrator.java` |
| Prompt 组装与引用结构 | `documind-L3-rag/.../prompt/RagPromptBuilder.java`、`RagCitation.java` |
| 检索反馈学习与术语管理 | `documind-L3-rag/.../controller/RetrievalFeedbackController.java`、`QueryTermMappingController.java` |
| 全链路追踪与查询 | `documind-L3-rag/.../trace/RagTraceRecorder.java`、`.../controller/RagTraceController.java` |

---

下一篇 [《异步任务系统》](./05-async-tasks.md) 将展开 RocketMQ 半事务消息、Redis 并发控制、线程池拓扑、数据库 Outbox 任务表及 `@Scheduled` 定时巡检自愈机制。
