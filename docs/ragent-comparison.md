# DocuMind 与 Ragent 功能对比

核查日期：2026-10-28；2026-10-29 补充 RAG 框架进度，2026-11-03 补充会话/任务持久化进度，2026-11-04 补充配置驱动 ChatClient。对照本机 `/Users/lawrence/Desktop/ragent` 的当前源码，该版本已经包含 Agent V2；DocuMind 为 develop 工作区代码，包含本轮尚未提交的修改。

“已实现”表示业务代码已具备，不表示已部署或经过完整生产验收。“仅界面”表示前端页面/API 调用存在，但缺少 DocuMind 对应后端；不计为完整功能。本次没有运行 Ragent，也没有给两项目做全量回归，因此不做整体完成百分比或稳定性排名。

| 功能 | Ragent 当前代码 | DocuMind 当前状态 | 主要差距/后续方向 |
|---|---|---|---|
| 登录、用户与管理员管理 | 登录会话、用户及角色管理 | 已实现：登录、用户维护、角色上下文 | 仍需随部署做身份联调验收 |
| 知识库基础管理 | 创建、修改、删除、模型与空间配置 | 已实现：名称/Collection 约束、模型校验、初始化状态 | 核心管理流程已具备 |
| 本地文件、URL 导入 | 两类接入及定时来源配置 | 已实现：上传、元数据、真实 MIME、失败候选回收 | OCR 和结构化格式增强另列 |
| 分块配置与人工维护 | 配置分块、增删改、启停及批量管理 | 已实现：定长/文本边界、人工增删改、批量启停、保留向量过滤 | 仍缺结构感知分块和精确 Token 预算 |
| 分块与向量一致性 | 有分块、索引及异步任务实现 | 已实现：原子发布、版本/租约复查、失败终态、重复消息防护 | 保留当前不自动重跑模型的业务策略 |
| URL 定时刷新 | Cron、变更检测、调度租约与日志 | 已实现：变更检测、全过程截止时间、原子发布、持久文件回收 | 独立调度管理页面未补齐，已有诊断 API |
| 文档及知识库删除 | 逻辑删除和底层资源清理 | 已实现：事务登记、提交后删除、失败重试、Collection 禁止复用 | 历史无法追溯的孤儿资源未自动盘点 |
| 预览、下载与诊断 | 源文件/正文预览、处理日志 | 已实现：鉴权预览、原文解码、阶段耗时、保留策略、主动内容隔离 | 浏览器全链路验收仍待做 |
| 上传和访问防护 | 有上传限流、身份及管理相关实现 | 已实现：共享上传许可、URL 公网检查、管理员管理边界 | 当前采用共享库，不是用户私有库/多租户 |
| 结构化文档解析 | ParsedDocument/Block、Markdown/CSV/Excel 专用解析 | 部分：Tika 统一纯文本提取及类型/资源边界 | 标题、表头、Sheet、代码块及来源结构未保存 |
| OCR、图片及扫描 PDF | 有 MinerU、图片解析相关代码，依赖外部服务 | 未实现：明确拒绝图片摄取/无正文扫描件 | 后续接 OCR 服务及图片资产生命周期 |
| 结构分块及向量文本 | 结构 chunker、ChunkBudget、embeddingText | 部分：按字符窗口或文本边界分块，直接向量化 content | 表格/代码拆分、章节上下文、展示/向量文本分离 |
| Embedding 与向量存储 | 多 Provider、PG/Milvus 等实现 | 已有可用基础：Ollama、pgvector、分批、并发、响应契约校验 | 多 Provider 可按需扩展；Milvus 是可选后端，不是必须迁移项 |
| 基础知识库检索 | 检索器并接入问答流程 | 部分：带业务启停和归属过滤的 pgvector TopK 服务 | 没有接入真实聊天链路，目前无问答闭环 |
| RAG 问答、SSE、停止生成 | RAGChatService、StreamChatPipeline、任务取消 | 已有 L3 检索/Prompt 与持久化、L1 可配置 OpenAI 兼容流式适配；POST chat 暂返回 501 | 实际供应商联调、L3 生成/SSE 与前端对接 |
| 会话、消息、引用、反馈 | 会话/消息持久化、证据组装、反馈 | 已有会话管理接口、消息/引用快照、任务幂等与终态收尾 | 真实生成接入、反馈写入及浏览器联调待做 |
| 多轮记忆、摘要、查询改写 | ConversationMemory、摘要及 QueryRewrite | 未实现业务链路；部分设置值只是默认展示 | 历史上下文、摘要与改写需真正参与请求 |
| 意图树、术语映射、多路召回、Rerank | 有管理服务和召回编排、后处理代码 | 管理页面部分存在，后端核心未实现 | 意图路由、关键词通道、召回合并及排序 |
| 知识图谱/GraphRAG | 有 Graph API、LightRAG 客户端，需配置外部通道 | 仅图谱界面与调用代码 | 缺图谱查询、同步及图谱召回服务 |
| Trace、评估、推荐问题、业务审计、看板 | 有对应业务 Controller/Service 和评估代码 | 多个页面存在，后端业务未实现 | 分块日志不是完整问答 Trace；缺指标、评测和审计闭环 |
| 系统设置及 AI 配置 | 有模型与 RAG 设置等能力 | 部分：可读取模型配置；部分 RAG 设置为硬编码默认值 | “queryRewrite.enabled=true”等展示值不代表对应功能已实现 |
| Pipeline 摄取 | 有定义/任务引擎，但当前知识库 Pipeline 入口明确暂停 | 前端隐藏，后端明确拒绝 | 不把 Ragent 的暂停入口算作成熟可迁移功能 |
| Agent、Skills、MCP、长期记忆、人工确认 | 当前版本有独立 Agent 模块及示例 MCP 服务 | 未实现 | 属于基础 RAG 之后的独立阶段 |

当前可概括为：知识库摄取与管理底座已建立；结构化摄取能力只做了基础版；完整 RAG 问答及 Agent 尚未实现。下一步最合适的是最小 RAG 闭环：问题 → Embedding → 现有检索服务 → Prompt → 模型生成 → SSE → 会话消息/引用。

## 源码核查入口

DocuMind：

- `backend/pom.xml`：实际装配 identity、repository、doc、kb、console 等模块，现已装配 L3-rag 基础模块，真实问答与 Agent 仍未完成。
- `backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/KnowledgeDocumentServiceImpl.java`：上传、分块、人工操作入口与诊断。
- `backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/PgKnowledgeVectorSearchService.java`：现有基础向量召回。
- `backend/documind-L4-console/src/main/java/com/documind/console/controller/ConsoleSettingsController.java`：设置接口，其中部分 RAG 能力仅输出默认值。
- `frontend/src/pages/`、`frontend/src/services/`：已有页面和 API 调用，须与实际后端路由对照，不能只按页面计完成度。

Ragent：

- `rag/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImpl.java`：知识库入口及明确暂停的 Pipeline 分支。
- `rag/src/main/java/com/nageoffer/ai/ragent/core/parser/registry/ParserRegistry.java`、`core/parser/model/`、`core/chunk/`：结构化解析、分块及 embeddingText。
- `rag/src/main/java/com/nageoffer/ai/ragent/rag/service/pipeline/StreamChatPipeline.java`：记忆、改写、意图、检索、引用及生成编排。
- `rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/`：多通道召回与 Rerank；`rag/core/graph/`：图谱通道。
- `infra-ai/src/main/java/`：Chat、Embedding、Rerank 的 Provider 适配。
- `agent/src/main/java/`、`mcp-server/src/main/java/`：Agent 与示例 MCP 能力。

## 本轮交付与验证

KB-27 已修复：主动格式默认 attachment；所有源文件带 nosniff、沙箱 CSP 和禁止缓存响应头；原文件字节不修改。源文件响应与管理权限定向测试共 10 项通过；前端解码和安全预览白名单 11 项检查通过，历史 SVG 不再生成应用同源预览 Blob。未做真实浏览器脚本执行演练，未跑全量测试。

根目录 ToDO.md 已按用户最新要求写入本对比表，用于跟踪当前功能状态和后续差距；本文件保留更完整的源码核查说明。代码未暂存/提交，未部署；此前数据库迁移仍需按已有文档安排。

2026-10-29 RAG 基础框架及验证说明见 [源码阅读文档](rag-framework.md)。框架不等于已完成聊天闭环。
