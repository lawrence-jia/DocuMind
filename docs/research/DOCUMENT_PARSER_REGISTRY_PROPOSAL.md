# DocuMind 多解析引擎方案（待实施）

> 此为讨论阶段方案。最终采用 simple / builtin / enhanced 三引擎，当前实现与验证见 [融合说明](WEKNORA_DOCUMENT_INGESTION_INTEGRATION.md)。

日期：2026-11-12。范围：文件导入、解析、OCR、图片资产与原文定位，止于分块之前。

本文是本轮评审方案，尚未据此修改运行代码。替代此前“Java Tika + 可选 HTTP DocReader”的设计。允许复用 WeKnora 的 Python 解析组件；Java 侧注册、配置、路由及导入编排按 DocuMind 的模块边界重新实现。

## 1. 架构决策

- 完整移除 Tika：解析器、类型探测、存储模块依赖、MIME 映射、测试及前端选项一并处理，不保留 Tika 降级路径。
- Java 维护唯一的引擎注册中心和路由器。Python 不重复解释租户路由规则。
- `simple` 在 Java 进程中处理文本格式；`builtin` 通过 gRPC 调用 Python DocReader。
- MinerU、PaddleOCR-VL 的自建与云版本分别注册，Java 直接适配各自服务 API，不经 DocReader 转发。
- `anydoc` 通过原生库绑定在 JVM 进程内转换 Office，注册为可选能力。加载失败时明确显示不可用。
- 所有引擎转换为同一提取结果。OCR 补齐、图片引用替换、来源范围校正完成后，才发布提取结果。
- `auto` 是路由模式，不是解析引擎。第一版依赖确定性规则，不用大模型判断文件是否为论文。

```mermaid
flowchart TD
    A[本地上传 / URL 导入 / 定时刷新] --> B[保存原件、计算哈希、确认格式]
    B --> C[加载服务端配置作用域与知识库规则]
    C --> D[ParserRouter]
    D --> E[ParserEngineRegistry]
    E --> S[simple：Java 文本解析]
    E --> G[builtin：Python DocReader gRPC]
    E --> N[anydoc：进程内原生库]
    E --> M[mineru / mineru_cloud：HTTP API]
    E --> P[paddleocr_vl / paddleocr_vl_cloud：HTTP API]
    S --> R[统一提取结果]
    G --> R
    N --> R
    M --> R
    P --> R
    R --> O[按需 OCR 补齐、资产归档、定位校正]
    O --> V[质量与完整性检查]
    V --> X[提取缓存与独立预览]
    X --> Z[交给现有下游流程]
```

## 2. 引擎职责与支持范围

| 注册名称 | 执行方式 | 主要输入 | 职责 |
| --- | --- | --- | --- |
| `simple` | Java 内存解析 | txt、md/markdown、csv、tsv、json、jsonl | 快速保留/转换结构，无远端解析依赖 |
| `builtin` | Python DocReader，gRPC | PDF、doc/docx、xls/xlsx、ppt/pptx、EPUB、HTML/MHTML、XMind、常见图片 | 通用复杂文档提取、嵌入图片、来源定位、必要 OCR |
| `anydoc` | Rust 原生库 + Java 绑定，进程内 | 已通过绑定与样本验证的 Office 格式；可逐步加入 ODF、RTF、EPUB | 快速转换，输出 Markdown 和嵌入资产 |
| `mineru` | Java → 自建服务 HTTP API | 先保证 PDF/图片，Office 等由服务协议版本和能力配置确定 | 论文、双栏、表格、公式等高保真提取 |
| `mineru_cloud` | Java → 云端异步任务 API | 以接入版本及账号能力为准 | 上传、提交、轮询、下载与结果归一化 |
| `paddleocr_vl` | Java → 自建完整 pipeline API | PDF、图片 | 版面、OCR、表格、公式与配置支持的图表识别 |
| `paddleocr_vl_cloud` | Java → 云端任务 API | 以接入版本及账号能力为准 | 云端版面解析与结构化识别 |

表中的复杂格式是目标范围。引擎是否可处理某一文件，需要同时满足：适配器支持、部署依赖可用、租户已启用、实际服务版本支持。不能仅复制 WeKnora 的后缀列表后就报告“支持”。

DOC/PPT 等旧格式可能需要 DocReader 镜像中的 LibreOffice。`builtin` 能力信息必须体现转换依赖是否就绪。音频/视频不纳入本次文档提取范围。

`simple` 的具体行为：

- TXT：识别 BOM 与字符编码，保留段落和行号，不按任意长度切碎正文。
- Markdown：保留标题、代码围栏、表格和公式；内嵌图片进入统一资产处理，代码块中的图片语法不执行。
- CSV/TSV：正确处理引号、换行与分隔符，输出表格/行元素和原始行定位；首行是否为表头由配置决定，默认不丢弃首行。
- JSON/JSONL：保留数据类型、数组顺序、字符串标识符，输出可读结构和 JSON Pointer/行号；保留 `00123`、`N/A`、`NULL` 等字符串。
- 内存读取受文件与结果大小限制；大于限制时明确失败。JSONL/CSV 可使用流式读取，但仍只生成文档元素，不生成检索分块。

HTML 虽然以文本存储，仍默认交给 `builtin`，因为它涉及 DOM、阅读顺序、表格及资源处理。

## 3. 注册中心与路由

第一版使用 Spring 注入 `List<DocumentParserEngine>` 构造注册表，不做动态插件加载、反射扫描或远端插件执行。

建议的核心对象：

- `DocumentParserEngine`：提供引擎 ID、能力描述、配置校验和 `parse(request, context)`。
- `ParserEngineRegistry`：按 ID 管理实现，拒绝重复 ID，输出当前作用域下的能力列表及不可用原因。
- `ParserRouter`：合并规则、校验授权、选择引擎，返回可记录的 `ResolvedParsePlan`。
- `ParserConfigResolver`：从服务端身份上下文、知识库及持久化配置生成有效设置。
- `DocumentExtractionService`：执行已解析的计划，统一完成 OCR/资产/质量检查与缓存发布。

`ResolvedParsePlan` 包含：选择的引擎及配置实例、选择原因、有效选项、配置修订号、允许的备用引擎、能力快照。持久化的计划不包含密钥。

路由顺序：

1. 先执行部署与租户的硬性限制：允许引擎、文件格式、大小、是否允许云端处理。
2. 文档显式指定的引擎（必须在允许范围内）。
3. 知识库对后缀/处理场景的规则。
4. 租户级后缀规则。
5. 系统默认规则。

禁止规则始终有效，文档选择不能覆盖租户的禁用与云端限制。同一层规则需有明确优先级，保存时拒绝同优先级的冲突匹配。

建议默认策略：

| 输入 | 默认选择 |
| --- | --- |
| 轻量文本格式 | `simple` |
| Office | `anydoc` 已加载且支持该格式时选它，否则在执行前选 `builtin` |
| PDF | `builtin`，保留逐页文本/扫描识别 |
| HTML/MHTML、XMind | `builtin` |
| EPUB | 第一版 `builtin`；anydoc 验证后可由规则选择 |
| 独立图片 | `builtin`；已配置的扫描/版面场景可指定 PaddleOCR-VL |
| 论文/技术研报场景 | 由知识库场景规则指定 `mineru` 或 `mineru_cloud` |

后缀本身无法区分“普通 PDF”和“双栏论文 PDF”。第一版通过知识库用途或上传时的解析方案表达这一意图，不声称自动识别文档语义。

失败策略：显式引擎不可用、认证失败、文件损坏、超限时返回明确错误。自动模式只有配置了备用路径，才允许对约定的可恢复失败重试；记录每次尝试和最终引擎。默认不从自建引擎自动转到云端，不轮流调用所有引擎。

## 4. 租户配置与当前项目的边界

当前 DocuMind 没有完整的租户模型、知识库租户字段与贯穿查询的租户隔离。日志组件中固定的 `tenant = "documind"` 不代表业务已经支持多租户。

建议先建立解析配置作用域：

- `ParserScopeResolver` 从可信服务端上下文解析配置作用域；现有单租户部署返回固定默认作用域。
- 配置存储以 `scope_id` 区分，知识库可覆盖规则和非敏感选项。
- 云端密钥、认证信息保存在服务端配置实例中，接口只返回脱敏状态；文档配置不允许提交任意服务地址或密钥。
- 缓存键、解析任务、配置修订和能力缓存带作用域；任务执行时重新校验归属与权限。

该阶段具备按作用域选择解析配置的接口，但不宣称具备完整的多租户数据隔离。若需要不同真实租户同时使用，必须在启用前补齐身份、知识库、文档、任务、原件、资产与数据库查询的租户归属和隔离，不能开放一个由前端任意填写的 `tenantId`。

建议配置分为三类：

| 配置 | 保存内容 | 管理范围 |
| --- | --- | --- |
| 引擎配置实例 | 引擎类型、地址、凭证引用、模型/协议版本、并发与超时 | 系统/租户管理员 |
| 路由规则 | 格式、场景、首选与允许备用实例 | 租户默认、知识库覆盖 |
| 文档选项 | OCR 模式/语言、公式/表格选项、Excel 首行规则 | 文档级，在策略允许范围内 |

同一种引擎允许多个配置实例，例如自建 MinerU 与不同账号的 MinerU Cloud；注册表管理引擎实现，配置存储管理实例，二者不混在一起。

## 5. builtin：gRPC 与 OCR

复用 WeKnora 的解析模块和协议定义时，保留来源版本及许可证，增加我们自己的适配与契约测试。Python 只执行已选定的解析参数。

本地 WeKnora 的协议事实：

- `Read(ReadRequest)` 为普通请求/响应。
- `ReadStream(ReadRequest)` 先返回正文/元数据，再逐个返回图片，是**服务端结果流**。
- 两者输入均为单个 `bytes file_content`，并非客户端分片上传。

目标接入方式：

1. 先兼容现有 `ReadStream`，用于复用与联调；请求字节大小和单消息大小均显式受限。
2. 正式文件流通道增加兼容性 RPC：`ReadUpload(stream UploadFrame) returns (stream ReadStreamResponse)`。首帧为文件与选项，其后为固定上限的二进制分片，Python 临时落盘，上传结束后解析，结果继续流式返回。
3. 保留原有 RPC，避免破坏上游兼容性；正式 DocuMind 客户端优先使用 `ReadUpload`，明确的旧版本兼容模式才使用 `ReadStream`。
4. 取消与超时须向 Python 传播，回收解析子进程和临时文件；图片逐个消费/暂存，流完整结束后才发布结果。

输入流式传输能避免 Java 组装整份 Base64/请求副本；部分解析库仍需完整文件或 bytes，不能因此宣称 Python 全程恒定内存。第一版仍保留可配置的文件大小、页数、像素和输出预算。

OCR 设计：

- PDF 逐页判断原生文本与扫描页；原生页保留文本，扫描页执行 OCR，全页强制 OCR 为显式选项。
- `builtin` 需要具备完整 OCR 路径。不能仅把扫描页渲染成图片就报告文本提取成功。
- 文本/Office 中的嵌入图片，按配置使用本地 OCR 或已启用的 OCR 提供者补齐；图片文字放回对应位置。
- MinerU/Paddle 已完成的 OCR 不重复执行；仅对明确标记的待识别资产调用补齐步骤。
- `ocr=off` 时保留图片与来源，并给出“扫描页未识别”的质量状态；空文本的纯扫描件不能冒充可索引文本。

## 6. anydoc：Java 进程内接入

WeKnora 使用 Rust anydoc 的 C ABI，经 cgo 静态链接，当前本地绑定是 `anydoc = 0.2.4`。这套 Go 代码不能直接作为 Java 库调用。

建议采用 **Java 17 + JNA + 小型 Rust C ABI 动态库**：

- 复用/参考已有 C ABI，固定 anydoc crate 版本，构建可由 JVM 加载的 `.so` / `.dylib`。
- 暴露窄接口：文件字节/格式/预算输入，Markdown、资产、可用定位和结构化错误输出；配套释放函数。
- 不依赖 Go 运行时、不启动 CLI 子进程、不走 HTTP，不用 Apache POI 替换实现后继续称其为 anydoc。
- 按部署平台提供原生构建产物；启动时验证版本、ABI 和最小样本。加载失败将 `anydoc` 标记为不可用。
- 第一轮先验证 DOCX/XLSX/PPTX 的正文、表格、图片、公式及资产生命周期；旧格式通过真实样本后再公布支持。
- PDF 默认留给 `builtin`，anydoc 不作为扫描件或复杂 PDF 的通用默认处理器。

进程内原生调用无法靠 Java `Future.cancel()` 保证硬终止，原生崩溃也影响 JVM。因此其资源预算必须落实在转换器内部；需要强隔离的任务由租户规则选 `builtin`。方案不把线程超时描述为进程隔离。

## 7. MinerU / PaddleOCR-VL 适配

四个引擎使用独立适配器，共用 HTTP 连接、任务轮询、下载预算与取消机制。

- MinerU 自建：按已配置或探测确认的协议版本选择客户端；本地 WeKnora 已区分新版任务 API 与旧 `/file_parse`，不能假定所有部署都使用同一套参数。
- MinerU Cloud：跟踪提交后的任务 ID，解析任务重试优先恢复轮询；不因一次网络超时重复创建收费任务。
- PaddleOCR-VL 自建：对接完整文档 pipeline，例如 `/layout-parsing`；只提供 OpenAI 兼容推理接口的 VLM 服务不等于已经包含版面检测、裁剪、排序和表格恢复。
- PaddleOCR-VL Cloud：明确接入厂商、产品与 API 版本。WeKnora 本地实现为 AI Studio 云 API，百度其他 OCR 产品的凭证和响应不能混用。
- 统一保留公式 LaTeX、阅读顺序、表格结构、页码和 bbox；复杂合并表格保留 HTML 表格，避免强行转为有损的平面 Markdown。
- 格式和能力按适配版本记录；云凭证仅用于该实例，结果下载不转发到不相关地址。

## 8. 统一提取结果与生命周期

扩展现有 `DocumentExtraction`，保持缓存/预览可接用：

- `markdown`：完整、可读、已完成必要 OCR 的正文。
- `elements`：按阅读顺序排列的标题、段落、列表、表格、公式、图片等原文元素。这些是文档元素，不是检索 chunk。
- `assets`：图片标识、媒体类型、持久化引用、原始引用及 OCR 状态。
- `sourceBlocks`：正文 Unicode code point 范围与原文定位。PDF bbox 采用左上角原点、页面归一化坐标；页码/行号从 1 开始。
- `metadata`：页数、工作表、引擎/模型/适配器版本、OCR 情况、耗时及能力信息。
- `warnings`：缺少来源定位、部分图像无法识别等可解释质量信息。

不同引擎能提供的来源精度不同：有页码但没有 bbox 时只记录页码，不能生成虚假的精确定位。OCR 插入与图片 URL 改写之后，必须重新映射正文范围。

导入与解析任务分开：上传成功只表示原件已存储、记录已创建。解析任务使用现有异步任务基础设施，前端可查看 pending/running/succeeded/failed 状态；此处不新增独立消息系统。

缓存标识建议包含：配置作用域 + 文档/原件哈希 + 确认后的格式 + 已解析的引擎实例 + 有效选项 + 配置修订 + 解析器/模型版本。没有可靠服务版本时使用管理员维护的实例修订号。更改解析设置或模型后不能复用旧提取结果。

保留现有原件版本隔离、删除防复活、刷新候选原件和发布事务。失败不覆盖上一次完整结果，流中断也不发布半份 Markdown/图片。

## 9. Tika 清理清单与项目落点

实现时需覆盖：

1. 父 POM 的 Tika 版本及 dependencyManagement。
2. L1-doc 的 Tika 依赖、`TikaDocumentParser`、以 Tika 为主的旧测试。
3. L1-repository 的 `tika-core` 与 `DefaultFileStorageServiceImpl` 类型探测。存储层接收已经确认的文件描述，不再自行依赖文档解析器探测。
4. L2 上传、URL 导入、刷新中的 `TikaInputStream`，以及 `MimeTypes` 推导扩展名的调用。
5. `DocumentExtractor` 中硬编码的引擎名称、HTTP Base64 协议及 Tika 回退。
6. 前端 `tika`/旧远端引擎选项，迁移测试与环境说明中的旧配置。
7. 因 Tika 移除而消失的传递依赖：确实需要的 PDFBox/POI 等测试或生产依赖必须显式声明，最终检查 Maven 运行时依赖树无 Tika。

后缀用于选择格式规则，但不盲信文件名：建立小型 `FileFormatRegistry`，统一别名、媒体类型和签名校验；ZIP 容器检查 OOXML/EPUB/XMind 标识，旧 Office 校验 OLE 内容。非文本签名与后缀冲突时拒绝或明确报告。Java 不为类型探测重新引入完整通用解析框架。

L1-doc 放注册、路由接口、格式表与引擎适配；L2-kb 放知识库配置解析、任务与提取持久化；管理模块提供配置管理界面/API。L1 不反向依赖身份与知识库表，执行上下文由上层传入。

历史文档 `parser_engine=tika` 需要显式数据迁移为 `auto`，保留历史提取审计信息但使旧缓存失效；移除旧引擎配置而不修改既有已执行迁移文件。原有 V3 若已发布则新增迁移。

## 10. 实施顺序与验收

| 阶段 | 可交付结果 | 验收重点 |
| --- | --- | --- |
| 1 | 注册中心、配置作用域、规则解析、统一结果、simple | 路由优先级/禁止规则、编码、CSV/JSON 保真、重复注册和不可用原因 |
| 2 | builtin gRPC、OCR、资产/来源/缓存接入；删除 Tika 全部依赖 | 混合 PDF、中文扫描件、Office 图片、流取消/中断、无 Tika 依赖 |
| 3 | anydoc 原生绑定与构建产物 | 进程内真实转换、重复调用无内存泄漏、图片匹配、平台加载和预算错误 |
| 4 | MinerU/Paddle 自建与云端四个适配器 | 服务协议契约、真实样本、任务恢复、公式表格定位、模型修订缓存失效 |
| 5 | 租户/知识库规则配置、能力展示、迁移与文档收口 | 配置边界、无凭证泄露、历史文档重新解析、上传/刷新/预览一致 |

各阶段以完整可用能力发布，未接通的引擎显示“未配置/不可用”，不以空实现假装完成。云端真实调用需要实际服务账号；契约测试通过与生产服务验收分开记录。

## 11. 核对依据

本地 WeKnora：提交 `cbdcebabf48c5ee2d6868b370326aa8341703f62`。

- `internal/infrastructure/docparser/engines.go`、`engine_registry.go`：引擎职责、支持范围、可用性与 Reader 构造。
- `docreader/proto/docreader.proto`、`internal/infrastructure/docparser/grpc_parser.go`：Read/ReadStream、完整字节输入及结果流。
- `internal/types/tenant.go`：租户级引擎端点、凭证与选项；知识库规则另行保存。
- `internal/infrastructure/docparser/anydoc/backend_cgo.go`、`third_party/anydoc-go/Cargo.toml`、`include/anydoc.h`：Rust C ABI、静态链接、版本及内存释放。
- MinerU/Paddle 四个 converter：本地/云服务协议与异步任务结果处理。

官方核对：

- [AnyDoc 官方仓库](https://github.com/firecrawl/anydoc)：Rust 实现与现有绑定，Java 接入需自行适配。
- [MinerU 官方使用文档](https://github.com/opendatalab/MinerU/blob/master/docs/en/usage/quick_usage.md)：服务部署及 API 文档入口，具体部署以匹配的版本为准。
- [PaddleOCR-VL 官方文档](https://www.paddleocr.ai/latest/en/version3.x/pipeline_usage/PaddleOCR-VL.html)：完整 pipeline、版面服务及结构化输出。
