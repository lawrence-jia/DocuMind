# WeKnora 流水线补齐：自动导入、图片子任务、溯源与表格

更新：2026-11-14。对照本地 WeKnora `cbdcebabf48c5ee2d6868b370326aa8341703f62`。Java/Web 适配沿用 WeKnora 的阶段顺序和数据语义；任务队列使用本项目 RocketMQ，持久 outbox 和领取记录使用 PostgreSQL。

| WeKnora 代码 | DocuMind 对应实现 |
| --- | --- |
| 上传原件、创建记录、派发文件处理任务 | `KnowledgeDocumentServiceImpl.upload`：先存原件，再用事务消息原子提交文档和处理任务；HTTP 不执行解析 |
| `knowledge_process.go`：convert → normalize → store images → source index → chunk | 原有 `DocumentExtractor`、`ExtractionNormalizer`、`ResourceExtractionProcessor`，然后 `SourceIndex` 和带范围的切块 |
| `chunker/protectedPatterns`、`buildUnitsWithProtection`、`header_tracker` | `ProtectedContent` 与 `DocumentChunkingService`：保护表格、代码、图片引用；7500 码点上限；续表携带表头 |
| `sourceloc/assign.go` | `SourceIndex`：查询与切片范围相交的来源，绑定 quote/source_hash，未覆盖的有效正文标记 partial |
| `processChunks`、`enqueueImageMultimodalTasks` | `KnowledgeDocumentIndexWriter` 先提交主文本/向量和图片 outbox；`ImageEnrichmentService.dispatch` 随后派发 |
| `image_multimodal.go`：OCR / caption 子块、父块关系、向量化、重试与 fan-in | `ImageRecognition`、`ImageEnrichmentService`、`DocumentImageConsumer`；生成 image_ocr / image_caption 子块，独立索引，全部图片结束后结束父任务 |
| PDF 页面定位与展示边界 | 原件 hash 校验的 `DocumentSourceController`、`SourcePagePreview`；页面由 DocReader 渲染为被动 JPEG，Web 叠加真实坐标 |

参考来源许可证保留在 `backend/docreader/vendor/WEKNORA-LICENSE`；上述 Java 实现为逻辑适配。

```mermaid
flowchart TD
    U[上传原件并计算 SHA-256] --> Q[事务消息：文档记录 + 持久处理任务]
    Q --> H[HTTP 返回：已加入处理队列]
    Q --> W[后台读取原件并选择引擎]
    W --> P[正文 / 内嵌图片 / 扫描页图 / 来源范围]
    P --> N[清洗、表格规整、图片私有转存与 resource 引用]
    N --> C[结构保护切块 + 来源范围和 quote 绑定]
    C --> I[主文本、向量和图片 outbox 同事务发布]
    I --> R[主文本可检索，父任务保持处理中]
    I --> M[每张图片的独立任务]
    M --> O[OCR 与图片描述：事务外调用]
    O --> K[image_ocr / image_caption 子块 + 向量 + 真实来源]
    K --> F{所有图片是否结束}
    F -->|尚未结束| M
    F -->|全部结束| D[父任务成功，或记录图片增强失败]
```

## 上传与事务

文件上传成功后，不再停留在等待人工点击处理的状态，也不自动打开提取预览发起第二次解析。原件上传在数据库事务外；文档行、文件发布登记和任务受理在 RocketMQ 本地事务回调内一起提交。投递失败或本地事务失败不会返回伪成功；提交回执不确定时依现有事务回查及持久任务状态确认。

## OCR 与描述的时机

知识库 builtin PDF 保留电子页文字提取和扫描页渲染，将图片 OCR 延后到主块发布之后。内部 `defer_ocr` 阶段标记不会覆盖用户的 `ocr_mode=always`：强制整页渲染仍然生效。MinerU、PaddleOCR-VL 等引擎自身的识字仍属于解析阶段；聊天临时附件保留同步识字，以便即时分析。

每张图的后置任务分别生成 OCR 和描述结果，不把描述直接拼接覆盖父文本块。子块保留 parent_chunk_id、image_ref、parse_version、source_locators，并进入 pgvector；父块删除或禁用后，子块不会被召回。

文档的 OCR 开关和语言、任务选中的视觉模型 ID 在创建图片任务时保存。`ocr_mode=off` 不会在后置任务里被偷偷重新打开。未配置视觉模型时，OCR 使用本仓库 DocReader/Tesseract；描述记录 `caption_status=unconfigured`，管理预览会说明。配置视觉模型后，OCR 和描述使用不同的系统提示词；可用的 OCR 实测结果用于定位，VLM 不生成伪坐标。

## 可靠性与收尾

- outbox 与主块在同一事务创建，事务回滚不会派发孤立图片任务。派发成功但回执丢失可以重投，任务领取只允许一个消费者成功。
- 初次执行后最多重试 3 次；退避与派发时间分开保存。旧消息不能跳过退避并消耗重试次数。
- 解析版本、任务 ID、领取令牌和租约共同阻止旧版本或失去领取权的模型结果落库。
- 主文档锁串行化每个图片任务的发布与最终计数，不会由一张先完成的图片提前结束整篇文档。
- 重试耗尽保留主文本，记录失败任务，父任务退出处理中，不无限等待。重新处理生成新版本，旧任务不能覆盖它。
- 定时 URL 刷新在原件与主索引发布时完成刷新租约的结算，图片增强另行完成；图片任务不会持有已经释放的刷新锁。`source_published` 保留审计关联。

## 溯源和表格

切片保存 Unicode 码点 start/end、context_header、source_locators。续表的表头单独保存；**content 始终是原文连续范围**，表头仅加入 embedding 输入和检索展示，不污染来源偏移。修改切片正文后清除不再可靠的坐标。

检索结果将位置带到 RagCitation 和消息来源快照。前端可按页查看原件，并叠加归一化、左上角原点的 bbox。页面请求在渲染前后都检查原件 hash；原件被刷新、禁用、删除或用户失去权限后，不能把旧框画在新文件上。

电子 PDF 沿用解析器提供的真实区域。扫描页使用 Tesseract TSV 的实测行框，仅唯一匹配的文字获得精确范围；没有可靠坐标时显示页级定位，重复或无法识别的内容不编造坐标。页面渲染提供单页 JPEG，不在应用同源上下文执行上传 PDF 的主动内容。

普通 Markdown 表格按完整行切分，续块携带表头，HTML 表格保留必要结构；代码中的表格示例不改写，图片表达式和 resource 句柄不从中截断。超长保护区域沿用 WeKnora 的 7500 码点安全上限，优先沿换行续块；续表补回表头。极端超长单元格仍可能需要硬分割，不宣称无限大小的表格都能整表保留。

## 部署

1. 按源码重建 DocReader：`docker compose -f docker/docreader/docker-compose.yml up -d --build`。默认镜像升级为 `documind/docreader:3`，`DOCREADER_REVISION=3`。
2. 后端部署时应用 V6；V1–V5 未修改。迁移新增块位置/类型/父关系、图片任务 outbox 和原件发布标记。
3. `DOCUMENT_MULTIMODAL_ENABLED=true` 默认启用后置图片处理。`DOCUMENT_IMAGE_VLM_MODEL_ID` 可指向 `ai.chat.candidates` 中已启用且 `supports-images=true` 的模型；为空时选 vision-model 或默认模型的图片能力。
4. `DOCUMENT_IMAGE_MAX_RETRIES=3`、`DOCUMENT_IMAGE_TIMEOUT_SECONDS=600`；`DOCUMENT_IMAGE_OCR_LANGUAGE=chi_sim+eng` 作为缺少文档语言配置时的默认值。
5. 未配置视觉模型时需要可用的 DocReader 来执行后置 OCR；仅使用增强引擎的部署也需配置 OCR 后端或关闭可选的图片增强。

本次未迁移实际业务数据库。历史文档需重新处理以生成块级位置和图片子块。

## 验证范围

使用独立 PostgreSQL、RustFS 和源码构建的 DocReader 3 验证真实混合 PDF：切块前只有电子页文本和扫描图，主索引发布后生成扫描页 OCR 子块与向量，子块携带第 2 页、原件 hash 和实测 bbox，重复投递不重复写入。还验证了退避、重试耗尽、旧版本、领取令牌替换、父块禁用过滤和单页渲染。

本地 HTTP 模型契约验证 OCR/描述提示词和多模态请求体；未使用生产云模型账号。Chrome/mock API 验证页内高亮、原件版本失效、鉴权图片、附件预览和拖放/粘贴。真实 RocketMQ broker 的运行验收不包含在这些测试中；消息回调事务和 consumer/outbox 分别有契约及数据库验证。

最终验证：Java 281 项，278 通过、3 项环境跳过；Python 13 项通过；独立 PostgreSQL 的 13 项和 V6 Flyway 的 3 项已实际执行。前端 TypeScript、生产构建、修改界面 ESLint 与 Chrome/mock API 检查通过。ESLint 沿用资源目录阶段的临时兼容配置（仓库原 react-refresh 推荐配置与 ESLint 8 不兼容）。
