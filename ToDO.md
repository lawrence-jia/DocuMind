# DocuMind ToDO：完善知识库功能

> 更新日期：2026-10-27。目标分支：`develop`。
> 对照基线：本机 Ragent（`/Users/lawrence/Desktop/ragent`，HEAD `ff93871a`）与 DocuMind（HEAD `a6a77fe` **加当前工作区未提交代码**）。
> 本文依据源码静态核查整理，未通过联调验证的能力不视为验收通过；不以类存在、页面存在或编译通过代替业务完成。

当前目标是把知识库从创建、接入、解析、分块、向量化、人工维护、定时更新到删除回收的生命周期做完整。完整聊天、Agent、MCP、图谱和复杂 Pipeline 不属于本轮必做范围。

## 维护方式与优先级

- `[ ]` 表示待实现或待验收；只有代码、必要测试和对应业务验收都完成后才改为 `[x]`，并在条目后记录测试结果。
- **P0**：数据正确性、状态一致性、请求结果与实际结果不一致的问题，优先修复。
- **P1**：知识库基础功能与前后端流程补齐，本轮必须完成。
- **P2**：对齐 Ragent 的高级文档处理能力，分阶段完成。
- “对齐”表示 Ragent 已有可参考实现；“加固”表示根据 DocuMind 当前实现提出的改进，不代表 Ragent 已完全解决。
- 每完成一项，更新本文状态、验收证据和剩余限制；保留工作区变更供源码阅读，未经明确要求不提交或推送。

## 1. 当前已经具备的基础

下列能力已在源码中出现，不需要从零重写，但仍需经过本文末尾的验收。

| 业务 | 当前实现 | 主要限制 |
|---|---|---|
| 知识库管理 | 创建、重命名、详情、分页、文档数量统计、删除事务消息 | 创建校验与并发、模型配置更新、资源初始化补偿需补齐 |
| 文件接入 | 本地上传、URL 抓取、S3/RustFS 存储 | 缺少解析能力前置判断、上传并发控制与孤儿文件补偿 |
| 文档管理 | 列表、详情、编辑、删除、启停、预览、源文件返回、名称搜索 | 编辑调度不联动；文档启停未同步向量 |
| 分块处理 | RocketMQ 触发、Tika 提取、段落切分、关系表写入、Ollama 向量化、PgVector 写入 | 参数固定、替换不原子、并发与失败处理不完整 |
| 分块人工维护 | 新增、编辑、删除、单个及批量启停 | 新增、编辑、启用没有建立或更新向量 |
| URL 定时刷新 | 到期扫描、数据库租约与心跳、ETag/Last-Modified/Hash 检测、执行记录、卡住文档恢复 | 调度配置同步、失败记录、文件回收与执行结果判断存在缺口 |
| 处理日志 | 分块日志分页、状态及阶段耗时 | 失败阶段耗时、实际块数、向量写入耗时口径需修正 |
| 管理界面 | 知识库、文档、分块页面及 API Service | 部分选项超出后端能力，需契约与浏览器验收 |

**事实修正**：当前删除知识库会拒绝仍含有效文档的知识库，要求先删文档；并非任意非空知识库一键级联删除。PgVector 使用共享表按 `collection_name` 隔离，并非每库创建一张物理向量表。事务消息提供本地事务与消息投递的协调，不等于对象存储与数据库的跨系统强一致。

## 2. 推荐实施顺序

第一批先完成 KB-01～KB-06，保证现有数据和任务处理正确；第二批完成 KB-07～KB-14，打通管理、调度和清理；第三批完成 KB-15～KB-21，对齐结构化摄取能力。权限、迁移、前端与测试条目随各批同步推进。

```mermaid
flowchart TD
    A[第一批：分块与文档向量一致性] --> B[任务幂等、失败恢复与原子替换]
    B --> C[第二批：配置编辑、定时刷新与资源回收]
    C --> D[第三批：解析器注册、结构化分块与摄取编排]
    D --> E[全链路验收与文档更新]
    E --> F[下一阶段：RAG 问答]
```

## 3. 人工维护知识：让正文、启停状态和向量保持一致

### KB-01 · P0 · 新增、编辑和重新启用分块时同步向量【对齐】

- **现状**：`KnowledgeChunkServiceImpl.create/update` 只维护关系表；`enableChunk/batchToggleEnabled` 只在禁用时删向量，启用没有恢复向量。
- [ ] 复用 `ChunkEmbeddingService`，新增启用分块后生成并写入向量；编辑启用分块后重新计算并更新向量。
- [ ] 单条和批量重新启用时恢复向量；禁用块编辑后保持不参与检索，启用时使用最新正文。
- [ ] 模型请求放在短写事务之外；关系表与 PgVector 同数据源时验证共同事务回滚，避免“正文已改、向量未改”。
- [ ] 批量 ID 去重，校验归属、数量上限与分块序号；并发新增不能造成序号和计数异常。
- **Ragent 参考**：`KnowledgeChunkServiceImpl` 的 `syncChunkToVector/embedPersisted`、`VectorTargetResolver`。
- **验收**：新增、编辑、禁用、再次启用后检查两张表；模拟 Embedding 失败，确认没有半更新、重复向量或错误计数。

### KB-02 · P0 · 文档整体启停联动向量【对齐】

- **现状**：`KnowledgeDocumentServiceImpl.enable` 更新文档和分块 `enabled`，没有删除或重建向量。
- [ ] 禁用文档后移除其向量；启用时重建允许启用的分块向量。
- [ ] 明确定义文档禁用后再启用是否恢复之前的单块禁用选择，并在前后端统一，避免悄悄启用人工屏蔽内容。
- [ ] 文档启停与分块任务、定时刷新互斥，提交前重新检查状态。
- **验收**：禁用文档的向量不可用于检索；重新启用的向量数量和内容与有效分块一致。

### KB-03 · P0 · 分块参数真正驱动执行【修复＋对齐】

- **现状**：`executeChunk` 固定调用 `splitIntoChunks(fullText, 500, 50)`；`overlap` 未使用，超长单段也未强制切短。
- [ ] 解析并校验 `chunkStrategy/chunkConfig`；明确字符或 Token 单位，统一前端字段与默认值。
- [ ] 实现基础固定长度及边界切分、重叠和超长段落保护，非法配置在上传/编辑时拒绝。
- [ ] 未实现的策略在界面隐藏、后端明确拒绝；不能保存一种策略而静默执行另一种策略。
- **验收**：不同参数产生可预期的不同结果；覆盖长段落、空文本、中英文、边界长度和错误 JSON。

## 4. 执行分块任务：可重复、可恢复、不会破坏旧数据

### KB-04 · P0 · 先计算新结果，再原子替换旧分块与向量【对齐＋加固】

- **现状**：旧分块和向量先删除，随后逐条插入、最后才调用 Embedding；失败可能留下部分新数据并丢失旧结果。
- [ ] 先完成解析、切分、向量化与校验，再以短事务整体替换关系表和 PgVector 数据。
- [ ] 状态与 `chunkCount` 使用实际入库数量；清洗后跳过空块时不能仍用 `textChunks.size()`。
- [ ] 缺失向量服务、知识库不存在或无有效内容时明确失败/空结果策略，不能跳过向量步骤后仍报告完整成功。
- **Ragent 参考**：`DefaultIngestionKernel`、`ChunkIndexWriter`、`RelationalChunkSink`、向量 `ChunkSink`。
- **验收**：解析、模型、关系表或向量写入任一步失败，旧结果仍可用且无部分新结果；成功后只保留完整新结果。
- **边界**：同一 PostgreSQL 数据源可以验证本地事务原子性；以后增加 Milvus、对象存储等外部落点，需另做补偿/版本切换，不能认为 `@Transactional` 能回滚外部系统。

### KB-05 · P0 · 消费幂等、任务版本与并发控制【加固】

- **现状**：HTTP 触发有 `status != running` 条件更新，但 `executeChunk` 没有任务版本校验或执行锁；旧消息可再次处理文档。
- [ ] 为任务建立稳定标识/版本；消费前判断是否已完成、过期、被删除或禁用。
- [ ] 手动分块、MQ 消费、定时刷新、人工编辑和删除采用统一的文档并发规则。
- [ ] 长任务的租约/版本保护覆盖最终写入，避免旧任务覆盖新任务、删除后重新插入孤儿分块。
- **验收**：重复投递、两实例并发、重试、执行中删文档、卡住恢复后旧任务继续运行，都不会产生重复或过期写入。

### KB-06 · P0 · 事务消息和失败反馈形成可验证闭环【对齐＋加固】

- **现状**：`RocketMQProducerAdapter` 记录本地事务结果后直接返回；`executeChunk` 捕获异常后只写失败状态，不再抛出。回查对 payload/body 使用直接强转。
- [ ] 本地事务回滚时，生产者向调用者返回失败，前端不能收到“触发成功”。
- [ ] 验证 Broker 回查实际 payload 类型与反序列化路径，参考 Ragent 类型化 `TransactionChecker.bodyType()`，覆盖真实序列化后的消息。
- [ ] 回查判断与任务标识关联，避免仅凭当前 `running` 状态误判另一轮任务。
- [ ] 明确可重试错误与业务失败策略：由 MQ 重试或由显式重试任务恢复；不能假定捕获异常后 Broker 仍会重投。
- **验收**：断网回查、本地事务失败、模型超时、消费进程退出、重试耗尽均有确定状态、日志和恢复入口。

## 5. 管理知识库与文档配置

### KB-07 · P1 · 知识库创建、更新和模型选择校验【对齐＋加固】

- **现状**：名称去空白后查重却写入原始名称；创建依赖先查后插；`rename` 只改名称，前端更新契约还包含 `embeddingModel`。
- [ ] 统一名称规范化与落库规则，校验空值、长度、Collection 格式，利用数据库约束处理并发重复。
- [ ] 明确软删后 Collection 是否可复用；当前 SQL 全局唯一约束与仅检查有效记录的规则需要统一。
- [ ] 校验模型真实存在、启用、Provider 可用且维度匹配；显式指定无效模型时拒绝，不静默回退另一个模型。
- [ ] 明确已有向量时更换模型的策略：拒绝或执行完整重建，不能只改元数据；前端与 API 同步。
- **验收**：并发创建、含空白名称、删除后重建、错误模型、同维度不同模型切换都有明确行为。

### KB-08 · P0 · 编辑文档时同步校验和调度记录【对齐】

- **现状**：`update` 只更新部分文档字段，不同步调度表，也未更新请求中的 `processMode/pipelineId`。
- [ ] 上传和编辑复用配置校验：来源、模式、分块参数、Cron 合法性和最小周期。
- [ ] 迁入调度服务职责，集中实现 `upsertSchedule/syncScheduleIfExists`。
- [ ] 编辑 URL/Cron、开启或关闭同步、启停文档时同步 `enabled/nextRunTime`；更换 URL 时重置旧站点的 ETag/Hash 基线。
- [ ] 定义字段清空与省略的语义，运行中禁止不兼容的配置修改。
- **验收**：对原本未开启同步的 URL 文档开启同步能创建任务；关停后不再扫描；改 Cron 后按新时间执行。

### KB-09 · P1 · 人工编辑保护与文档详情一致【对齐】

- **现状**：VO 和前端已包含 `chunksEdited`，当前转换仅做字段拷贝，未填充编辑判断。
- [ ] 实现并验证人工修改标记，覆盖新增、修改、删除；区分系统启停更新，避免时间戳推断误报。
- [ ] 重新分块前提示会覆盖人工修改，成功后重置标记；定义定时刷新遇到人工修改时的处理规则。
- [ ] DTO/Request 重复类型收敛，统一分页上限、搜索 limit 上限、状态枚举和布尔字段映射。
- **验收**：编辑后列表显示提示；重新分块需要确认；字段保存后重新打开详情与实际执行配置一致。

## 6. 定时刷新 URL 文档

### KB-10 · P0 · 刷新结果、租约归属和失败日志一致【对齐】

- **现状**：`ScheduleRefreshProcessor` 调用会吞异常的 `executeChunk` 后直接 `markSuccessIfOwned`；异常路径没有完整写回执行记录的失败状态。
- [ ] 检查分块执行结果/最终状态，只有新索引发布成功才标记刷新成功并推进内容基线。
- [ ] 所有失败、跳过、失去租约路径完整记录原因与结束时间，避免执行记录永久停在 `running`。
- [ ] 检查带 `IfOwned` 写回的返回值；失去租约后不得发布新文件、索引或成功状态。
- [ ] 将通用 `ForkJoinPool.commonPool()` 替换为有界专用执行器，处理队列满、任务超时与优雅停机。
- **Ragent 参考**：`ScheduleRefreshProcessor` 的最终状态检查、`markFailedIfOwnedOrMarkLeaseLost` 与文件清理。
- **验收**：304、相同 Hash、内容变化、解析失败、HTTP 错误、心跳失效分别落入正确状态；失败不阻断下一次调度。

### KB-11 · P0 · 刷新过程中回收文件并保护旧版本【对齐＋加固】

- **现状**：`oldFileUrl/newStored` 已声明，但没有完成旧文件清理及失败后新文件补偿。
- [ ] 新文件、元数据与新索引发布成功后再回收旧文件；失败时回收未被引用的新文件并保留/恢复旧元数据。
- [ ] 上传、切换、分块、租约失效等阶段分别定义清理责任；删除失败可重试、可观测。
- **验收**：连续刷新与失败重试不累积孤儿文件；数据库 URL 始终对应可读取且与索引版本一致的文件。

## 7. 删除与资源回收

### KB-12 · P0 · 删除文档的完整清理与失败补偿【对齐＋加固】

- **现状**：删文档会删分块、向量和调度配置，但没有清理调度执行记录及分块日志；物理文件删除失败仅打印警告。
- [ ] 明确日志保留策略：清除或按审计保留，不能无规则留下孤儿记录。
- [ ] 文件回收移到数据库提交后/可靠清理任务；记录并重试失败，避免事务回滚后文件已经消失。
- [ ] 删除与在途刷新、分块任务协调；接入结构化解析后同时回收图片等衍生资源。
- **验收**：重复执行清理安全；存储短暂失败后最终回收成功；删除后后台任务不会恢复已删内容。

### KB-13 · P0 · 知识库删除与 Collection 复用竞争【加固】

- **现状**：现有知识库清理消费者已可对失败项抛异常触发重试，这部分应保留。
- [ ] 保持“非空库先删文档”的当前规则并在前端说明；删除检查与并发上传建立共同约束。
- [ ] 清理事件绑定资源版本，或在清理完成前禁止 Collection 复用，避免延迟旧消息删除新库文件和向量。
- [ ] 清理事件、回查、消费者的 Topic 和业务键统一；重复清理不影响其他知识库。
- **验收**：删除与上传并发、消息延迟与重投、删除后同名重建均不会误删或留下有效孤儿文档。

### KB-14 · P1 · 资源初始化与上传失败补偿【对齐＋加固】

- [ ] 纯参数校验在上传文件之前执行；文档落库失败后回收已上传对象。
- [ ] 创建库的对象目录/向量索引初始化失败时有清晰的补偿或重试，不把数据库回滚当作外部存储回滚。
- [ ] 远程临时文件、输入流在成功/异常/取消时释放；已有文件大小限制保留并补充边界验收。
- **验收**：数据库、S3、模型配置错误等故障不产生不可追踪的孤儿文件或半初始化知识库。

## 8. 文档解析、分块与摄取能力对齐

### KB-15 · P1 · 类型识别与解析器注册【对齐】

- **现状**：只有直接调用的 `TikaDocumentParser`，缺少 `DocumentParser/ParserRegistry`；创建的 `PDFParserConfig` 未接入实际 Tika 解析流程。
- [ ] 按真实 MIME 与解析能力路由，区分展示扩展名和真实类型；拒绝不支持的文件，及时回收对象。
- [ ] 明确 Tika 输出长度、解析超时、空结果和扫描 PDF 的处理，不将无文本扫描件报告为正常摄取。
- [ ] 提供能力描述接口，借鉴 Ragent `IngestionSpecSchemaProvider`；前端表单与后端支持保持一致。
- **验收**：伪装扩展名、损坏文件、不支持格式、长文档和扫描件返回明确结果。

### KB-16 · P2 · 结构化文档模型与专用解析器【对齐】

- [ ] 在 `L1-doc` 引入 `ParsedDocument/Block/Provenance/AssetRef` 等结构，先支持标题、段落、列表、代码、表格。
- [ ] 迁移 Markdown、CSV、Excel 专用解析，保留标题层级、表头、Sheet 和来源信息；Tika 作为通用补充。
- [ ] 图片、扫描 PDF 的 OCR/MinerU 作为后续子阶段，定义服务不可用时的行为和资产回收。
- **验收**：多 Sheet、长表格、代码块、章节标题在分块后仍能保留可理解的上下文和来源。

### KB-17 · P2 · 结构感知分块与统一预算【对齐】

- [ ] 对照 `BlockAwareChunkerDispatcher/ChunkPacker/ChunkBudget`，按段落、表格、代码等类型分块，保留章节上下文。
- [ ] 定义超长表格/代码的拆分规则，统一字符与 Token 预算；Token 估算不能冒充精确计数。
- [ ] 将算法从文档 Service 移到 `L1-doc`，同一配置执行结果可重复。
- **验收**：为不同格式准备样本文档和预期结构，验证长度、重叠、表头复用、正文完整性。

### KB-18 · P2 · 展示正文与向量文本分离【对齐】

- **现状**：分块实体没有 `embeddingText` 与完整结构元数据；向量化直接使用 `content`。
- [ ] 持久化向量文本、章节与来源元数据，新增安全的数据迁移及旧数据回填规则。
- [ ] 重新启用/重建向量使用同一份持久化向量文本，保留稳定 chunk ID；人工修改后的元数据策略明确。
- **Ragent 参考**：`Chunk/EmbeddedChunk/ChunkMetadata/ChunkAssembler`、`ChunkMetadataResolver`。
- **验收**：首次摄取与之后重建使用一致文本；前端展示正文不被索引专用内容污染。

### KB-19 · P2 · 摄取内核与落点职责拆分【对齐】

- [ ] 将 MIME 识别、解析、分块、向量化、索引组织为统一执行链路；手动与定时入口复用。
- [ ] `L2-kb` 管业务状态/任务；`L1-doc` 管解析分块；仓储管存取；在允许依赖的编排层连接，避免 L1 同级循环依赖。
- [ ] 定义结构化结果和阶段耗时，不再靠“方法没有抛异常”推断摄取成功。
- **验收**：入口不同不改变解析和索引结果；每一步均可注入失败验证。

### KB-20 · P1 · 模型与向量空间契约【对齐＋加固】

- [ ] 保留已有条数与维度校验，补充非有限数值、空向量、响应排序与模型配置校验。
- [ ] 分批调用 Embedding，限制单批文本量，设置超时、并发和明确的重试策略；扩展 Provider 按需求进行。
- [ ] 校验实际数据库列维度，而非只打印配置维度；定义共享表空间“存在”的含义，避免把表存在等同于特定 Collection 已初始化。
- [ ] PgVector 单块及批量删除带 `collection_name` 条件，校验 upsert 不会把其他空间的同 ID 行迁移过来。
- **验收**：错维度、乱序响应、缺模型、跨 Collection 操作都被正确处理，无静默降级和跨库影响。

### KB-21 · P1 · Pipeline 的能力边界与前端选项【修复】

- **现状**：DocuMind 接收 `pipeline` 配置，但执行仍走普通切块；前端还会请求未实现的 Pipeline 列表。
- [ ] 本轮明确拒绝并隐藏 Pipeline 入口，或后续单独实现；不得显示选择成功却忽略模式。
- [ ] 避免缺失的 Pipeline API 导致知识库页面无关报错。
- **对照限制**：当前 Ragent 文档执行代码也明确提示“管道模式重构中，暂不可用”；不能将其算作已成熟、必须原样迁入的功能。
- **验收**：界面仅展示真实支持能力，直接调用未支持模式得到明确错误。

## 9. 上传防护、权限、预览与日志

### KB-22 · P1 · 上传并发与资源限制【对齐＋加固】

- [ ] 参考 Ragent `UploadRateLimitFilter/RagSemaphoreProperties/SemaphoreInitializer`，在 multipart 解析前限制上传并发，异常时释放许可。
- [ ] 对齐 Nginx `client_max_body_size` 与后端 50MB/100MB 限制；当前 Nginx 未显式配置该限制，需验证大于默认限制的请求能抵达后端。
- [ ] URL 接入明确允许的协议和目标地址范围；检查公共 HTTP 客户端的重定向、超时规则并补齐每跳校验，避免 SSRF。此项属于加固，非已验证的 Ragent 优势。
- **验收**：超限请求有清晰提示；集群并发受控；无 Content-Length 的超大响应、异常退出均不泄漏文件/许可。

### KB-23 · P1 · 后端权限与知识库数据边界【加固】

- **现状**：全局拦截器检查登录，知识库 Controller 未见统一管理员角色约束；前端路由守卫不能替代后端权限。
- [ ] 明确普通用户、管理员对创建、上传、编辑、删除、查看源文件的权限；后端强制执行。
- [ ] 明确共享知识库还是用户隔离；按该规则统一详情、列表、搜索、分块、日志和文件接口，防止跨 ID 越权。
- **验收**：普通用户直接构造管理请求被拒绝；所有资源查询遵循同一可见性策略。

### KB-24 · P1 · 原文件预览与处理日志真实可用【对齐＋修复】

- [ ] Markdown/TXT/CSV 原文预览与“提取正文预览”分开；当前 `preview` 统一走 Tika，需验证是否丢失 Markdown 格式。
- [ ] 验证带鉴权的 PDF、图片、Excel 下载/预览及文件名编码；支持格式和 MIME 列表一致。
- [ ] 失败日志保留已发生阶段的耗时；向量计算与向量写入分开统计，`chunkCount` 使用实际有效块数。
- [ ] 明确日志留存和敏感内容处理；必要时提供 URL 调度执行记录查询界面/API（这是管理可观测性补齐项）。
- **验收**：前端能定位失败阶段及原因，预览不会破坏原始格式，日志与真实执行结果一致。

## 10. 数据迁移、回归与验收

### KB-25 · P1 · 可重复的数据升级与配置管理【工程补齐】

- [ ] 为现有数据库提供增量迁移，不能只修改全量 `schema_pg.sql`；覆盖 JSONB、索引、后续结构元数据和任务字段。
- [ ] 校验 DO、DTO、VO、前端类型与实际列一致，明确历史数据默认值。
- [ ] 配置按环境注入，校验缺失配置；同步 Docker、数据库初始化与本地启动说明。
- **验收**：空库初始化和已有数据升级均成功，重复运行安全，旧文档可继续读取/重建。

### KB-26 · P1 · 按业务流程建立回归测试【验收门槛】

- **现状**：当前后端源码中未发现测试类；已有能力尚不能据此视为可靠性验证完成。
- [ ] 单元测试覆盖参数、分块边界、状态与权限；集成测试覆盖 PostgreSQL/pgvector、本地事务、MQ 真实序列化与回查。
- [ ] 使用可控模型/HTTP 服务模拟超时、304、内容变化、错误条数、错误维度和写入失败。
- [ ] 浏览器验证创建库、上传、编辑配置、分块、人工修改、启停、刷新、预览和删除；核对 HTTP 请求及存储状态。
- [ ] 测试记录包含命令、环境、样本文档、预期和实际结果；编译、单测、集成与手动验收分别记录。

本轮完成前，以下清单必须全部通过：

| 验收场景 | 通过标准 | 状态 |
|---|---|---|
| 创建与重命名知识库 | 规则一致、并发重复受控、模型维度合法 | 待验收 |
| 本地文件与 URL 接入 | 元数据及文件可读，失败可补偿 | 待验收 |
| 参数化分块与首次向量化 | 策略生效、数量准确、向量正确入库 | 待验收 |
| 新增/编辑/禁用/启用单块和批量操作 | 关系表和向量一致，失败无半更新 | 待验收 |
| 文档整体启停 | 不泄漏禁用内容，恢复规则明确 | 待验收 |
| 重分块失败 | 原有可用结果保留，可明确重试 | 待验收 |
| 重复消息与执行中删除 | 无重复结果、无孤儿和过期写入 | 待验收 |
| 修改 Cron 与 URL，开启/关闭同步 | 调度记录和下一次执行时间同步 | 待验收 |
| URL 304/Hash 相同/更新/失败/失去租约 | 状态准确、基线正确、无孤儿文件 | 待验收 |
| 预览、下载和处理日志 | 鉴权正常、内容及阶段耗时正确 | 待验收 |
| 删除文档后删除知识库 | 文件与向量最终清理，无误删新资源 | 待验收 |
| 普通用户直调、跨库 ID、大文件与并发上传 | 权限、空间隔离和资源限制符合规则 | 待验收 |

## 11. 源码阅读索引

按“前端动作 → API → Service → 数据/消息 → 验收”阅读。以下链接定位当前两个本机项目；目录迁移后同步更新。

| 业务 | DocuMind 入口 | Ragent 对照入口 |
|---|---|---|
| 知识库创建与删除 | [KnowledgeBaseServiceImpl](/Users/lawrence/Desktop/DocuMind/backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/KnowledgeBaseServiceImpl.java) | [KnowledgeBaseServiceImpl](/Users/lawrence/Desktop/ragent/rag/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeBaseServiceImpl.java) |
| 文档接入与执行 | [KnowledgeDocumentServiceImpl](/Users/lawrence/Desktop/DocuMind/backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/KnowledgeDocumentServiceImpl.java) | [KnowledgeDocumentServiceImpl](/Users/lawrence/Desktop/ragent/rag/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImpl.java) |
| 分块人工维护 | [KnowledgeChunkServiceImpl](/Users/lawrence/Desktop/DocuMind/backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/KnowledgeChunkServiceImpl.java) | [KnowledgeChunkServiceImpl](/Users/lawrence/Desktop/ragent/rag/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeChunkServiceImpl.java) |
| URL 刷新 | [ScheduleRefreshProcessor](/Users/lawrence/Desktop/DocuMind/backend/documind-L2-kb/src/main/java/com/documind/kb/schedule/ScheduleRefreshProcessor.java) | [ScheduleRefreshProcessor](/Users/lawrence/Desktop/ragent/rag/src/main/java/com/nageoffer/ai/ragent/knowledge/schedule/ScheduleRefreshProcessor.java) |
| 调度配置同步 | 当前缺少独立调度 Service | [KnowledgeDocumentScheduleServiceImpl](/Users/lawrence/Desktop/ragent/rag/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentScheduleServiceImpl.java) |
| 统一摄取与事务落点 | 当前在文档 Service 内编排 | [DefaultIngestionKernel](/Users/lawrence/Desktop/ragent/rag/src/main/java/com/nageoffer/ai/ragent/core/ingest/DefaultIngestionKernel.java)、[ChunkIndexWriter](/Users/lawrence/Desktop/ragent/rag/src/main/java/com/nageoffer/ai/ragent/core/ingest/sink/ChunkIndexWriter.java) |
| 前端请求及操作 | [knowledgeService.ts](/Users/lawrence/Desktop/DocuMind/frontend/src/services/knowledgeService.ts)、[KnowledgeDocumentsPage](/Users/lawrence/Desktop/DocuMind/frontend/src/pages/admin/knowledge/KnowledgeDocumentsPage.tsx) | [KnowledgeDocumentsPage](/Users/lawrence/Desktop/ragent/frontend/src/pages/admin/knowledge/KnowledgeDocumentsPage.tsx) |

## 12. 本轮完成后再推进

- RAG 问答、会话、SSE、引用来源及多轮上下文。
- 意图路由、多路召回、Rerank、图谱与问答 Trace。
- 复杂 Pipeline、Agent、MCP；Milvus/关键词/图谱索引等额外落点按需要扩展。
- 知识库检索验证可先用仓储级集成测试，完整聊天页面不作为本轮知识库完成的前置条件。

## 13. 更新记录

| 日期 | 变更 | 验证 |
|---|---|---|
| 2026-10-27 | 对照两项目当前源码建立 KB-01～KB-26，记录已具备能力、具体缺口、实施顺序与验收标准 | 源码静态核查；未执行运行时联调，本轮仅新增文档 |
