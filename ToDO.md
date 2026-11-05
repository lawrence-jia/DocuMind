# DocuMind RAG 差距对比与改进清单

> 对比基准：本机 Ragent `ff93871a`；DocuMind 当前 `develop` 工作区（基于 `7a2e928`，含未提交变更）。本清单按当前源码核查，不代表两项目的实际部署配置或运行表现。2026-11-04。
>
> 状态说明：**已有**＝源码中存在并接入相关流程；**部分**＝有组件、能力受限或尚未完成闭环；**缺失**＝当前源码未见对应业务实现；**待验收**＝没有真实环境证据，不能写成已通过。本次未运行 Ragent、未调用真实模型、未重跑完整测试。
>
> 范围：以 Ragent 的知识摄取、在线问答、评估和运维能力为参照，先建立可测的可靠 RAG，再有选择地扩展；不为对齐类数量照搬架构。DocuMind 保持 L0 公共地基、L1～L5 五层单向依赖。

## 基础管理迁移更新（2026-11-05）

已迁入 Ragent 的业务审计（管理变更记录、快照差异、分页详情）、意图树管理/缓存/分类/澄清/系统与知识库路由、样例问题 CRUD 与欢迎页、普通用户资料和改密入口、异步点赞/点踩/取消及历史回显。支持显式单库和自动意图范围；跨库分别向量化并按排名融合。MCP 执行、密码哈希、Trace/评测仍不在本轮实现范围。

部署需应用 `docs/database/migrations/20261105_management_features.sql` 并重启后端；源码接通不代表业务环境已完成迁移。接口与语义见 [管理迁移说明](docs/management-migration.md)。

## 一、先看完整链路

**Ragent 在线链路**（对应 `rag/.../service/pipeline/StreamChatPipeline.java:82-100`）：

`会话记忆 → 问题规范化/改写拆分 → 意图解析/澄清或系统回复 → 多通道检索 → 融合/重排/证据 → 引用与 Prompt → LLM 流式回复 → 会话与来源持久化/Trace`

其中，关键词、图谱、联网等是可选通道，不代表当前默认开启；多路能力需要各自的外部服务和配置。

**DocuMind 在线链路**（`backend/documind-L3-rag/.../service/RagChatService.java`）：

`用户选择一个共享知识库 → 登记会话/消息/任务 → 按知识库模型向量化问题 → L2 pgvector 有效分块过滤与 TopK → 距离阈值 → 有限长度证据/引用 Prompt → OpenAI 兼容 Chat 流 → SSE → 回答和引用落库`

无可用证据返回提示；模型、数据库等故障不应伪装成无命中。**源码已接通，不等于真实供应商、文档导入与浏览器端到端已通过**。

**离线链路**：两者都有文档导入、解析、分块、Embedding、索引和生命周期管理；Ragent 提供更丰富的结构化解析和摄取内核，DocuMind 已有事务、版本和资源回收保护，但结构信息、OCR 等仍欠缺。

## 二、逐环节对比

| 环节 | Ragent 基准 | DocuMind 当前情况 | 差距与改进目标 |
|---|---|---|---|
| 真实闭环 | 在线流式管线已连接多个阶段 | 单库检索、模型/SSE、保存及停止已有源码与隔离测试 | 先验证真实上传→向量→检索→真实模型→引用；区分配置和部署 |
| 会话与记忆 | 加载历史、追加消息；有摘要压缩 | 私有会话/消息持久化，但 Prompt 只含当前问题和证据 | 按 Token 预算接最近成功轮次；再做有版本的摘要 |
| 问题改写 | 术语规范化、历史消歧、改写与拆问；可回退 | 直接用原问题向量化 | 加可观测、可回退的改写/拆问，保留原问题 |
| 意图与范围 | 意图解析、歧义引导、系统问题分流与定向作用域 | 用户显式选库或按意图自动路由；支持澄清及 SYSTEM 分流 | 先可测的单库，再支持多库授权范围；意图路由按需求引入 |
| 向量召回 | 按作用域和预算召回，PG/Milvus 实现 | pgvector、单库、阈值过滤；有效集合先过滤再精确排序 | 保留启停/删除/归属过滤，做规模基准和安全 ANN 优化 |
| 关键词/混合召回 | 关键词 ES 通道、并行多通道及 RRF 融合 | 仅向量检索 | 先基于标注集验证关键词收益，再按需加混合召回 |
| 排序与证据门槛 | 去重、融合、Rerank、可配置证据闸门 | 余弦距离阈值与字符预算，无精排 | 增加分阶段预算、可选重排及分模型阈值标定 |
| 来源与回答 | 来源组装、行内引用、grounding 等 | 命中来源快照、引用 SSE 和展示 | 校验生成的引用编号、增强定位；权限与历史快照不能回退 |
| 模型与配置 | 多模型服务与能力分层 | Embedding 使用 Ollama；Chat 有 OpenAI 兼容配置驱动适配 | 真实供应商联调，统一模型能力和维度信息，不接受前端传地址/密钥 |
| 任务生命周期 | SSE、停止、任务管理 | 单实例有界执行、幂等、持久终态、超时/取消/断连 | 保留数据库裁决；多实例取消需共享状态/路由，不以进程内 Map 冒充分布式 |
| 导入与结构分块 | 多格式解析器、结构块、统一摄取内核 | Tika 纯文本和字符/文本边界分块；人工维护及生命周期 | 优先 Markdown/表格结构保留、展示文本与向量文本分离、可追溯定位 |
| OCR / 图片 | MinerU 与图片解析能力，依赖外部服务 | 图片/扫描文档目前未完成对应摄取 | 明确按格式选路、资产授权、成本/故障边界，不默认依赖外部服务 |
| 图谱/联网 | 有 LightRAG 与 Web 通道；默认关闭，图同步为 best-effort | 已迁移共享 LightRAG 的文档同步、管理浏览、来源筛选及可选图谱召回/RRF；联网未接入，实际运行待验收 | 沿用参考行为并说明一致性限制，手动验收图谱及模型配置，不把源码迁移等同运行通过 |
| Trace / 评估 | 有 Trace 节点查询和 `/rag/eval` 检索诊断 | 任务和部分阶段日志；无完整问答 Trace/评测闭环 | 补阶段级观测、离线标注集和检索/回答指标；不把诊断接口称为完整评测平台 |
| 反馈与追问 | 有反馈、推荐问题接口 | 会话来源展示已有，反馈写入未接 | 先做归属安全的反馈及基本评估，再考虑有证据约束的追问 |
| 配置/看板 | 有设置、Trace 等管理能力 | 系统设置只读展示实际配置；Dashboard 已提供业务统计及 Redis 短期缓存 | 按真实数据口径展示，尚无依据的指标不伪造；真实部署待验收 |
| 摄取 Pipeline | 有管理/引擎代码；**知识库导入 Pipeline 模式明确暂停** | 不作为现有能力 | 不以可见页面/接口算已打通，后续另立验收 |

## 三、分阶段待办（按依赖顺序）

### P0：先把现有链路跑通并固定正确性

- [ ] **RAG-01 真实单库闭环验收**：准备一个普通用户、一个独立样本文档；确认上传→解析→分块→向量写入→检索命中→真实 Chat SSE→引用→刷新历史。分别记录模型、版本、维度、数据范围、耗时和结果；真实 API 有费用，运行前确认预算。验收：截图/请求结果与真实 chunk ID 一致，不影响已有用户数据。
- [ ] **RAG-02 维度/环境一致性**：源码默认值、新建表、本机配置与数据库统一为 768，旧模型 ID 已迁移为 `snowflake-arctic-embed-768`；启动预检、旧空表迁移、非空旧表阻断与别名迁移已有定向测试。本机后端需重启以加载新配置；非空旧维度库的完整重嵌入仍未端到端验证，禁止补零或截断。
- [ ] **RAG-03 安全与生命周期回归**：真实/可控服务覆盖归属隔离、禁用/删除不召回、无依据、重复 requestId、同会话并发、首 token 前断连、完成/取消/删除竞争、模型超时及保存失败。验收：唯一终态、成功先落库再 finish、无错误重跑、刷新能还原部分回答。
- [ ] **RAG-04 运行与依赖预检**：增加明确的数据库 schema/索引维度、模型可达性、对象存储、消息队列健康诊断，区分“服务就绪”和“检索数据可用”；Dashboard 已接入业务统计，但不代替依赖健康诊断。验收：空库、缺表、模型不可达、维度不符时可定位且不刷无意义堆栈。

### P1：建立质量基线和可观测性

- [ ] **RAG-05 数据集与评测基线**：准备带授权、可复现、去敏的中英文样本，覆盖事实/术语/缩写、多跳、指代、无答案、禁用文档、冲突资料；标注问题、相关文档/分块、期望依据和是否可答。划分开发/验证/测试集并版本化；**每次仅改一个策略**，记录模型、索引、开关和成本。
- [ ] **RAG-06 指标及分阶段 Trace**：记录 requestId/taskId、阶段耗时、召回数、过滤原因、错误类别、模型版本/Token/成本（可得时），不得默认记录完整问题、证据或密钥；支持受控查询和保留期。验收：无命中、超时、调用失败、降级可区分；评测至少覆盖 Recall@K、MRR、引用准确性、无答案拒答、端到端延迟。
- [ ] **RAG-07 引用可信性**：仅引用本轮实际进入 Prompt 的证据；验证输出引用编号属于本次来源集合，不能把幻觉编号当真实链接。展示文档名和稳定定位（页/段/块按实际支持），历史快照与普通用户查看权限分离。验收：删除/修改源文档后历史可追溯且无法越权下载。
- [ ] **RAG-08 生效配置透明化**：系统设置已改为仅管理员查看当前进程的模型、维度、TopK、阈值、会话及上传限制，移除伪造参数；API Key 只返回是否配置，地址仅显示主机。配置来源、真实部署验证及在线修改仍未完成；验收需覆盖配置变更、启动绑定与 API 返回一致，密钥不进日志/响应/版本库。

### P2：多轮与查询理解

- [ ] **RAG-09 最近多轮上下文**：已接入同用户会话的成功问答对，排除当前轮及失败/取消回答；摘要和历史作为非证据背景，Prompt 设置输入字节和分项长度预算并预留输出上限。隔离测试覆盖指代上下文及归属；当前无通用精确 Token 计数，真实模型上下文窗口与指代效果仍待验收。
- [ ] **RAG-10 改写、拆问与术语映射**：已支持管理员维护全局字面子串规则、最近历史辅助改写及最多 3 个检索问题；无效响应/调用失败回退，取消不继续检索，结果按块去重。隔离测试已覆盖，真实模型效果、离线集收益/成本对照及术语管理页浏览器交互仍待验收。
- [ ] **RAG-11 历史摘要**：已增加摘要水位/版本、短事务 CAS、会话删除保护及失败回退；隔离数据库测试覆盖并发与迟到写入，真实长对话效果与恢复仍待验收。

### P3：检索质量与数据质量

- [ ] **RAG-12 结构化解析与分块**：先落地 Markdown 标题/段落、表格/代码边界及来源坐标；将展示正文与向量化文本区分，加入可配置 Token 预算。兼容旧数据，重新索引需可恢复且不影响正在使用的版本。验收：标题、表头、代码、页码/段落不丢失，更新/删除后无陈旧向量。
- [ ] **RAG-13 关键词与混合召回**：先用现有数据库能力或受控索引验证精确术语、缩写收益，再决定是否引入 ES；各通道使用相同知识库/启停/归属边界，去重后按排名 RRF 融合，不直接混比不同分数。验收：对照 RAG-05 基线报告 Recall/MRR/延迟/成本，无权限泄漏。
- [ ] **RAG-14 Rerank 与证据闸门**：引入可替换客户端、候选数/超时/最终 TopK 预算及明确降级状态。阈值按模型与数据标定；不得直接复用 Ragent 的 0.2 或混淆余弦距离与相关分。验收：有/无精排分、空证据、服务故障和低分噪声均有测试与评测对照。
- [ ] **RAG-15 多知识库与意图引导**：先定义共享库授权和跨库选择，再考虑意图树、歧义澄清及系统类问题分流；不同 Embedding 模型分别生成查询向量，跨空间用排名而非原始距离融合。验收：越权库不可选/不可检索、分流错误有回退和可观测信息。
- [ ] **RAG-16 检索性能**：以数据规模和基准决定 ANN；在启停/删除/归属过滤下比较精确 TopK 与近似召回，设置足够候选或回退，不能牺牲隔离。验收：报告 Recall、P95、并发和资源，并对数据更新做一致性测试。

### P3：产品闭环与扩展

- [ ] **RAG-17 反馈与追问**：已迁移按用户/消息归属校验的异步点赞、点踩、取消、版本化 upsert 和历史回显；页面已接通。真实 MQ/数据库验收仍待执行；推荐追问与评测闭环未实现，仍需有来源的 grounding。
- [ ] **RAG-18 OCR 与复杂格式**：按实际需求评估 MinerU/其他 OCR、图片、扫描 PDF 和 Office；资产上传、错误恢复、大小上限和密钥/外发策略必须明确。验收：扫描/普通 PDF 混合样本有可追溯页码、失败不会发布半成品。
- [ ] **RAG-19 多实例任务**：现有进程内句柄仅限单实例；扩容时设计共享状态、路由/取消、租约过期、重启恢复与跨节点幂等。验收：跨实例停止、实例宕机及迟到回调不覆写终态。
- [ ] **RAG-20 图谱和联网检索（可选）**：已按 Ragent 迁移 LightRAG + Neo4j 共享图谱、文档级 best-effort 同步、管理可视化和可选图谱召回/RRF；图谱证据按当前知识库及有效文档过滤，引用区分图谱文档证据与真实向量分块。未运行测试、构建或真实服务联调，联网尚未接入；单块更新不自动刷新、共享图不构成租户隔离、同步没有持久重试等参考限制仍保留。验收由用户手动进行。
- [ ] **RAG-21 摄取 Pipeline / Agent（独立阶段）**：Ragent 的知识库 Pipeline 模式仍暂停；Agent、MCP、工具与人工确认不是基础 RAG 的必选项。待基础链路稳定且需求明确后另立任务和权限边界，不把页面存在当业务完成。

## 四、以 Ragent 为基准，明确要改进的地方

1. **质量先于堆组件**：先固定评测数据、分层指标和基准，改写/多路/Rerank/图谱逐项对照，不以开关数量衡量效果。
2. **失败不伪装无命中**：Ragent 多通道实现中，部分通道异常会降为空结果（`MultiChannelRetrievalEngine.java:149-163`），后处理器异常会被跳过（`:221-235`）。DocuMind 应显式记录通道成功/空/超时/失败；所有必要通道失败时返回故障，不称为“知识库无资料”。
3. **保持隔离和数据一致性**：继续以 L2 的数据库过滤作为知识有效性来源，保留短事务、幂等、删除与迟到结果裁决；不可为了 ANN、关键词或图谱绕过授权过滤。
4. **有界与可取消**：限制并发、队列、Token、证据与总耗时；超时不仅放弃结果，还尽可能取消底层工作，明确无法中断的阶段及单实例边界。Ragent 的通道超时说明只放弃结果、不中断执行，不能直接当作取消保障。
5. **不要把开关等同真实模型**：Ragent 的 Rerank 存在只保序/截断的 Noop 实现；评测和运行诊断必须记录实际 Provider/模型与是否降级，不能只看 `enabled`。
6. **证据和隐私优先**：约束模型仅使用本轮证据、校验来源编号；默认不输出完整问题、文档、模型原文或密钥到日志/Trace，外发服务需明确授权。
7. **配置即事实**：显示当前启用的真实实现、模型与版本；Ragent 默认关键词/图谱/联网关闭，知识库 Pipeline 暂停，不能把这些列为默认可用或无条件复制。

## 五、关键源码索引

### DocuMind（仓库相对路径）

- 问答编排：[RagChatService.java](backend/documind-L3-rag/src/main/java/com/documind/rag/service/RagChatService.java)、[RagChatController.java](backend/documind-L3-rag/src/main/java/com/documind/rag/controller/RagChatController.java)
- 检索与过滤：[RagRetrievalService.java](backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/RagRetrievalService.java)、[PgKnowledgeVectorSearchService.java](backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/PgKnowledgeVectorSearchService.java)
- Prompt、引用：[RagPromptBuilder.java](backend/documind-L3-rag/src/main/java/com/documind/rag/prompt/RagPromptBuilder.java)、[RagCitation.java](backend/documind-L3-rag/src/main/java/com/documind/rag/prompt/RagCitation.java)
- 会话/任务：[ChatTaskService.java](backend/documind-L3-rag/src/main/java/com/documind/rag/service/ChatTaskService.java)、[ConversationService.java](backend/documind-L3-rag/src/main/java/com/documind/rag/service/ConversationService.java)
- 模型：[ConfiguredChatClient.java](backend/documind-L1-repository/src/main/java/com/documind/repository/chat/ConfiguredChatClient.java)、[OpenAiCompatibleChatAdapter.java](backend/documind-L1-repository/src/main/java/com/documind/repository/chat/client/OpenAiCompatibleChatAdapter.java)
- 前端：[chatStore.ts](frontend/src/stores/chatStore.ts)、[useStreamResponse.ts](frontend/src/hooks/useStreamResponse.ts)、[ChatPage.tsx](frontend/src/pages/ChatPage.tsx)

### Ragent（相对于本机 `/Users/lawrence/Desktop/ragent`）

- 在线管线：`rag/src/main/java/com/nageoffer/ai/ragent/rag/service/pipeline/StreamChatPipeline.java:82-100`
- 多路引擎与失败处理：`rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/MultiChannelRetrievalEngine.java:132-163,201-235`
- 改写：`rag/src/main/java/com/nageoffer/ai/ragent/rag/core/rewrite/MultiQuestionRewriteService.java:77-105`
- RRF 与证据闸门：`rag/src/main/java/com/nageoffer/ai/ragent/rag/core/retrieval/postprocessor/FusionPostProcessor.java:75-95`、`EvidenceGatePostProcessor.java:70-99`
- 摄取内核/结构解析：`rag/src/main/java/com/nageoffer/ai/ragent/core/ingest/DefaultIngestionKernel.java`、`core/parser/registry/ParserRegistry.java`
- Pipeline 暂停：`rag/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImpl.java:276-288`
- 检索诊断与 Trace：`rag/src/main/java/com/nageoffer/ai/ragent/rag/eval/EvalController.java`、`rag/controller/RagTraceController.java`
- 默认开关：`bootstrap/src/main/resources/application.yaml:90-118,152-190`
