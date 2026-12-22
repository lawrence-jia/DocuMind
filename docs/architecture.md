# DocuMind 架构与源码入口

从仓库根目录按[部署说明](../deploy/README.md)启动本机环境。浏览器只访问 DocuMind。普通用户在[问答工作区](http://127.0.0.1:5181/chat)提问，管理员在[管理中心](http://127.0.0.1:5181/admin)维护知识库、查看链路和修改运行配置。

## 从一份文档到一次回答

```mermaid
flowchart LR
    UI["React · Vite 5181"] -->|"REST / SSE"| API["Spring Boot 9090<br/>/api/documind"]
    API --> KB["知识库与入库任务"]
    KB --> Store["RustFS · S3"]
    KB --> MQ["RocketMQ"]
    MQ --> Worker["分块与索引"]
    Worker -->|"builtin"| Reader["DocReader · gRPC"]
    Worker -->|"发布版本"| DB[("PostgreSQL<br/>pgvector / pg_search")]
    API --> Chat["问答任务"]
    Chat -->|"QUICK 选库"| Quick["快速回答 · RetrievalPipeline"]
    Chat -->|"AGENT 选库"| Agent["智能推理 · KeelAgentChat"]
    Agent -->|"query"| Keel["Keel 会话与推理"]
    Keel -->|"回调"| Hooks["AgentHooks"]
    Quick -->|"按需由 MinimalAgent 规划"| Search["共享检索与证据快照"]
    Hooks -->|"检索或精读"| Search
    Hooks -->|"取证、纠偏、完成"| Keel
    Quick -->|"按需判定"| JEV["JEV"]
    Hooks -->|"JevRouter"| JEV
    Quick --> Result["按证据状态发布"]
    Agent -->|"复查运行与批准正文"| Result
    Result -->|"确认无据且各库授权"| General["独立生成通用回答"]
    Search --> DB
    Chat -->|"消息与终态"| DB
    Chat -->|"订阅与快照"| Redis[("Redis")]
```

上传成功时，索引可能仍在生成。检索读取已发布版本，并检查知识库范围、文档状态、有效期和分块启停。定位漏答时，先确认目标版本可检索，再沿任务记录核对模型实际读到的证据。

| 要查的问题 | 说明 | 代码入口 |
| --- | --- | --- |
| 文档为何未就绪，重建或取消后看到哪一版 | [入库与异步处理](ingestion.md) | [KnowledgeDocumentServiceImpl](../backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/KnowledgeDocumentServiceImpl.java) |
| 快速回答怎样召回、重排、补查和引用 | [检索与证据快照](retrieval.md) | [RetrievalPipeline](../backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/RetrievalPipeline.java) |
| 怎样接入智能推理，JEV 何时要求补查或改答 | [智能推理与核验](agent.md) | [AgentHooks](../backend/documind-L3-agent/src/main/java/com/documind/agent/AgentHooks.java) |
| 哪些回答可以发布，何时允许独立通用回答 | [回答依据与兜底策略](evidence-policy.md) | [GroundingService](../backend/documind-L3-rag/src/main/java/com/documind/rag/service/GroundingService.java) |
| 断线如何接管，怎样处理重试和取消 | [问答任务与多实例](chat-tasks.md) | [RagChatService](../backend/documind-L3-rag/src/main/java/com/documind/rag/service/RagChatService.java) |
| 如何回放检索、预览修复和撤回发布 | [反馈索引](feedback.md) | [RetrievalFeedbackController](../backend/documind-L3-rag/src/main/java/com/documind/rag/controller/RetrievalFeedbackController.java) |
| 如何复核正式成绩、分母和失败样本 | [DM200 测评](../evaluation/README.md) | [离线报告](../evaluation/report_dm200.py) |

## 按模式读图

在本地浏览器打开[交互图集](diagrams/index.html)。共 24 页，每页附自测题、参考答案和对应源码。方向键翻页，双击放大，拖动查看细节。蓝色标识快速回答，绿色标识智能推理，图中的手册条款是教学示例。

| 想了解的内容 | 从这里开始 |
| --- | --- |
| 模式分流、基础服务与 Keel 双向通信 | [01–02 系统与部署](diagrams/index.html#p01) |
| 解析、分块、索引发布、替代与事务消息 | [03–06 文档入库](diagrams/index.html#p03) |
| 快速回答、混合检索、MinimalAgent | [07–09 快速回答](diagrams/index.html#p07) |
| 两种模式各自的上下文、记忆与附件 | [10–11 证据与会话](diagrams/index.html#p10) |
| 断线接管、模型调度、配置、追踪及正式成绩 | [12–16 运维与评测](diagrams/index.html#p12) |
| Keel 回调时序、会话绑定与七个工具 | [17–19 智能推理](diagrams/index.html#p17) |
| 多跳取证、JEV 首判、纠偏和最终检查 | [20–22 检索与核验](diagrams/index.html#p20) |
| 两种模式如何确认无据、何时允许通用回答 | [23–24 证据策略](diagrams/index.html#p23) |

[图集定义](diagrams/atlas.js)统一维护布局、文案、自测与源码入口。[浏览页](diagrams/index.html)直接加载该文件，两者需放在同一目录。[draw.io 文件](diagrams/DocuMind-RAG.drawio)包含可编辑的分组和连线。

在仓库根目录执行 `node docs/diagrams/atlas.js --check`，可离线检查源码链接、关联文件变化和两种格式的一致性。出现变化时先对照实现核实对应图页。若在 draw.io 中手动改图，请先把要保留的修改同步到 `atlas.js`。确认后执行 `node docs/diagrams/atlas.js --write`，这会覆盖导出的图册。检查范围仅包含各页已关联的文件，新增功能仍需人工判断涉及哪些图。

## 模块边界

[后端 Maven 工程](../backend/pom.xml)使用 Java 17 和 Spring Boot 3.5。常规构建包含七个模块，启用 `keel-agent` Profile 时额外构建并装配 `documind-L3-agent`。应用从 [DocumindApplication](../backend/documind-L4-app/src/main/java/com/documind/app/DocumindApplication.java) 启动。

| 模块 | 负责的工作 |
| --- | --- |
| `documind-L0-foundation` | 统一响应和异常、用户上下文、消息封装、jOOQ 表定义 |
| `documind-L1-identity` | 登录、鉴权、用户与偏好设置 |
| `documind-L1-doc` | 解析引擎选择、正文归一化、分块和原文坐标 |
| `documind-L1-repository` | 模型客户端、向量与重排、对象存储、资源目录 |
| `documind-L2-kb` | 知识库、文档、数据源、分块、索引发布和检索数据访问 |
| `documind-L3-rag` | 会话、检索、附件、回答核验、流式任务和追踪 |
| `documind-L3-agent` | 可选的 Keel 连接、工具回调、证据管理和草稿校验 |
| `documind-L4-app` | 应用装配、数据库迁移、系统诊断、配置、审计和仪表盘 |

数据库结构以 [Flyway 迁移](../backend/documind-L4-app/src/main/resources/db/migration/)为准。保留已应用的脚本，结构变更新增迁移。通过 [jooq-codegen Profile](../backend/documind-L0-foundation/pom.xml)同步表和记录类型。可在仓库根目录运行 `python3 backend/check-persistence-boundaries.py` 检查数据访问边界。

## 鉴权与配置

- [前端](../frontend/README.md)从 `POST /auth/login` 取得令牌，通过 `Authorization` 原值发送。刷新时请求 `GET /user/me` 核实身份。下文接口均省略前缀 `/api/documind`。
- [SaTokenConfig](../backend/documind-L1-identity/src/main/java/com/documind/identity/config/SaTokenConfig.java) 对 `/auth/**`、`/error` 和 `/health/live` 放行。[KnowledgeAccessConfiguration](../backend/documind-L2-kb/src/main/java/com/documind/kb/web/KnowledgeAccessConfiguration.java) 要求知识库管理权限。普通用户通过 `GET /rag/knowledge-bases` 选择就绪知识库。会话、附件和原文页分别在服务端校验访问范围。
- [本机部署配置](../deploy/application.yml)定义端口、模型候选和资源限制。管理端通过 [SettingsController](../backend/documind-L4-app/src/main/java/com/documind/app/system/SettingsController.java) 读取版本号、保存草稿、撤回或请求应用。应用涉及 Java 服务重启，操作和回退步骤见[管理端配置](../deploy/README.md#管理端配置)。
- 存活探针只检查应用进程。管理端 `GET /admin/system/health` 检查数据库、Redis、消息队列、对象存储与 DocReader。模型调用是否成功要看具体问答任务的链路。
