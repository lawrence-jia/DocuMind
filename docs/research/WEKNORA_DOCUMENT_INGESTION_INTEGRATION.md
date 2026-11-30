# WeKnora 文档导入与解析：DocuMind 三引擎实现

更新：2026-11-14。参考本地 WeKnora 提交 `cbdcebabf48c5ee2d6868b370326aa8341703f62`。最初范围止于分块之前；自动入队、结构切块、图片异步增强和溯源展示现已补齐，见 [流水线补齐](WEKNORA_PIPELINE_COMPLETION.md)。

## 最终边界

Java 注册中心只提供 `simple`、`builtin`、`enhanced` 三个入口，`auto` 是路由模式。Tika 的生产代码、类型探测、Maven 依赖与前端入口已移除。`anydoc` 不在此次三引擎范围内。

- simple：Java 内存读取 TXT/Markdown/CSV/TSV/JSON/JSONL，保留标识符、字面字符串、引号换行、代码围栏和表格结构。
- builtin：仓库内 `backend/docreader`，独立 Python gRPC 服务。复用 WeKnora 的 23 个解析模块，保留来源和 MIT 许可证；补充本地 OCR，使用源代码构建镜像。
- enhanced：Java 外部服务适配器，配置提供者为 MinerU、MinerU Cloud、PaddleOCR-VL、PaddleOCR-VL Cloud。四种协议归入同一个注册入口。自建 MinerU 支持显式选择 legacy `/file_parse` 与 V1 任务协议；具体协议由部署配置确定。

simple 与 builtin 的默认路由按格式区分；文档可显式指定引擎，系统 `rag.document.parsing.rules` 可覆盖格式路由。当前项目仍为单个可信配置作用域，尚未引入真实的多租户身份与数据隔离。文档配置不能提交服务地址或凭证。

## 与 WeKnora 的步骤对应

| WeKnora 源码/步骤 | DocuMind 实现 |
| --- | --- |
| `engines.go`、`engine_registry.go`：注册与 Reader 选择 | L1-doc `DocumentParserEngine`、`ParserEngineRegistry`、`DocumentExtractor` |
| `builtin_converter.go`：轻量文本本地处理 | `SimpleParserEngine`，Java 保真转换 |
| DocReader gRPC 与统一 ReadResult | `BuiltinParserEngine` + `backend/docreader/proto/docreader.proto`；统一为 `DocumentExtraction` |
| `knowledge_source_locators.go:attachStructureBlocks` | `OfficeSourceAnchors` + `SourceAnchorAligner`，补齐缺失的 DOCX/PPTX/EPUB 定位 |
| `knowledge_process.go:4186` 起：换行/HTML 表格规整 | `ExtractionNormalizer`，先于任何图片引用改写 |
| `ResolveAndStore`：解析器图片与内嵌 payload | `DocumentAssetResolver`，收集引擎字节和 data URI |
| `ResolveRemoteImages`：远程图片 | 通过既有 `PublicFileHttpClient` 下载受限的公开地址；失败保留引用并报告提示 |
| 图片按正文出现位置排序、绑定资源 | 图片有内容 SHA-256、文档/提取批次归属；持久化后仅通过文档授权接口访问 |
| `buildSourceIndex`：改写后映射来源 | `MarkdownEdits` 同步改写 Unicode code point 范围，最终 locator 绑定 `source_hash` |
| Step 3：调用 chunker | 在此之前产出并缓存完整提取结果；既有切块算法继续使用该结果的 Markdown |

```mermaid
flowchart TD
    A[上传 / URL 导入 / 刷新] --> B[原件存储与 SHA-256]
    B --> C[格式确认与注册中心分发]
    C --> S[simple：Java]
    C --> P[builtin：Python gRPC]
    C --> E[enhanced：外部服务]
    S --> R[统一 Markdown、图片、元数据、来源范围]
    P --> R
    E --> R
    R --> F[缺失的 Office / EPUB 结构锚点补齐]
    F --> T[清理非法字符、统一换行、规整 HTML 表格]
    T --> I[解析器资产 / 内嵌图片 / 远程图片]
    I --> U[图片排序、持久化与引用替换]
    U --> H[重映射溯源范围并绑定原件 hash]
    H --> V[提取缓存与 Web 预览]
    V --> X[进入既有切块流程]
```

解析器返回的定位优先保留。缺失定位时按原件结构补齐：DOCX 段落和表格行、PPTX presentation 关系定义的幻灯片顺序及备注、EPUB spine 顺序与章节部件。重复文本无法唯一对应时不生成推测位置；数值匹配保留小数、符号与百分数差异。MinerU 旧版 0–1000 坐标与 MiddleJson 2.0 的 0–1 坐标分别处理，Paddle 按原页面尺寸归一化。

## 表格、图片与 hash

简单 HTML 表格转换为 GFM；合并单元格、嵌套表格和复杂列表保留必要的 HTML 结构、去除布局属性、按行换行。代码围栏和行内代码中的示例保持原样。先处理表格可以避免 `<img>` 被提前改写后又被表格转换器转义。

所有引擎都使用同一图片处理步骤。引擎图片和内嵌 data URI 不允许以未解析 payload 的形式混入下游；同一个引用指向不同图片时明确失败。公开远程图片按既有下载策略处理，不携带应用登录凭证。图片转存独立私有对象桶，正文持久化 `resource://<handle>`，展示时通过资源代理验证文档/知识库归属。原资产接口保留兼容读取。

V5 引入 `ResourceCatalog` 与 `ResourceExtractionProcessor`，新图片写入私有 resources 桶，资源目录和归属绑定与提取缓存共同发布；历史 V3 BYTEA 保留兼容读取。知识库提取和临时聊天附件共用此链路，直接聊天图片与附件原件单独保存在消息元数据。配置、生命周期和接口见 [资源目录与对话附件](RESOURCE_CATALOG_AND_CHAT_ATTACHMENTS.md)。

上传和刷新计算原件 SHA-256，解析时流式计算并核对，结果元数据与来源 locator 都绑定原件 hash。图片另算自己的 hash。范围单位始终是 Unicode code point，不能把 Java UTF-16 下标当成来源范围。

缓存依赖原件版本、格式、引擎/有效配置与解析修订。模型/服务升级时更新配置中的修订号。重新解析失败保留上次完整结果；原件刷新候选与当前版本分离；删除与发布通过数据库锁防止结果复活。历史没有 hash 的文档在提取产物中绑定实际 hash，索引发布成功时随原件快照补入文档记录。

## gRPC 与容器

保留 WeKnora 的 `ReadStream` 兼容入口；它的输入是完整字节、输出是结果流。新增 `ReadUpload` 接口执行真实的上行分片上传，Java 使用 64 KiB 分片，Python 临时落盘，随后返回正文/来源头和图片帧。共享截止时间和取消信号；Python 解析子进程组在超时或取消时回收。

Java 适配器位于 L1-doc。Python 服务同仓库、独立镜像，默认 Compose 同机部署，企业可以独立服务器或 Kubernetes 部署。启动、地址、密钥和限制见 `backend/docreader/README.md`。解析和 OCR 库仍可能需要完整文件；不把传输流式化描述为无限大小或恒定内存解析。

## Web 与迁移

上传/详情可选择自动、轻量文本、通用解析或外部增强；未就绪引擎明确禁用。独立“提取结果”展示正文、Markdown、页码/区域/Office 结构来源、原件 SHA-256 和资产处理提示，可重新提取。上传、刷新、提取预览与索引共用一套入口。

V4 迁移只转换历史引擎选择：tika → auto，markitdown → builtin；不改写已有 V3，不删除历史提取记录。旧缓存因解析器身份变化失效。实际业务库本轮未迁移。

## 验证方式与限制

- Java：三引擎注册/路由、真实 gRPC 分片、源字节 hash、CSV/JSON 保真、表格/图片顺序、Unicode 范围与结构锚点。
- 外部增强：四种提供者和 MinerU V1 的 HTTP 契约测试；真实云账号调用需要另行部署和凭证，尚未进行生产服务验收。
- Python：真实混合 PDF、中文 OCR、DOCX/Excel 图文、gRPC 错误与取消回收。
- PostgreSQL：独立测试库验证真实容器 OCR → 提取持久化 → 授权图片读取 → 缓存、候选版本及删除回收。
- 前端：TypeScript、构建、预览脚本，以及 mock API 的真实 Chrome 操作检查。

音视频、anydoc 和完整多租户改造未纳入本轮；图片描述子任务、表格保护和块级溯源已在后续补齐。不同引擎没有提供的精确坐标不会虚构，复杂图表/跨页表格质量仍取决于实际选用的解析模型。

最终验证：Java 报告合计 281 项，278 项通过、3 项依赖其他环境跳过，0 失败/错误；Python 解析与页面渲染 13 项通过。实际 Docker gRPC OCR + 独立 PostgreSQL、V6 历史库接管/未来版本拒绝、前端构建与 Chrome 操作检查均通过。Maven 依赖检查无 Tika，干净构建无旧 Tika 类。
