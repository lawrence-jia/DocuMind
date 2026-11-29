# DocuMind 文档提取调研

调研日期：2026-11-11。

范围：文件上传后的类型识别、正文读取、OCR、版面分析、表格/公式/图片提取，以及提取结果的表达与保存。到形成可供后续消费的文档结果为止，不讨论分块、向量化和检索。

依据：项目官方文档、官方仓库及本地 DocuMind 源码。本文是能力和实现路径调查，没有对各引擎运行同一批样本，不给出准确率或速度排名。仓库主分支能力可能领先于已部署的发行版；云服务、插件和商业版能力不等于社区版默认能力。

## 1. 核心发现

1. 文件支持范围与提取质量是两个维度。支持 PDF 上传，可能只表示读取已有文本层；支持图片上传，也可能只是把图片交给聊天视觉模型。
2. 处理路径通常分为按格式读取的轻量路径，以及包含 OCR、版面/表格识别的增强路径。两个路径可以共存。
3. OCR 触发条件很关键：整份文件无文字才触发、逐页检查、强制 OCR，会产生不同的完整性和成本。
4. 提取图片文件、识别图片中文字、解释图表内容，是三项独立能力。
5. 提取阶段的输出可以是页、段落、标题、表格、图片和单元格等原始结构元素。这些元素不等于用于检索的分块。
6. 对 DocuMind，最重要的改造是增加扫描件/图片处理，并把单一字符串输出升级为能保留结构与来源的文档结果。

## 2. 六个项目的文件范围与处理路径

### Dify

**文件范围**：官方知识库导入说明列出 PDF、DOC/DOCX、PPT/PPTX、XLS/XLSX、CSV、TXT、MD/MDX/MARKDOWN、HTML/HTM、XML、EPUB、EML/MSG、VTT、PROPERTIES。具体是否可用还受入口、ETL 配置和插件影响，不能把所有格式视为同一套内置解析器。

**实际处理**：按扩展名选择专用 Extractor。核查的内置 PDF Extractor 使用 pypdfium2 逐页读取已有文本层；当前源码还可提取图片资产并插入 Markdown 图片引用，但这不执行图片文字 OCR。DOCX 使用 python-docx 读取段落和表格，并处理图片；表格可转为 Markdown。旧 DOC、PPT 等格式在核查的 ExtractProcessor 中存在走 Unstructured 的分支，部署配置影响能力。

**增强路径**：可在工作流/知识流水线中配置 MinerU 等解析插件。MinerU 插件支持 OCR、表格和公式识别，能返回 Markdown、内容 JSON 与图片资产；需要另行安装、配置和接线。

**输出特点**：传统 Extractor 使用 Document 列表或文本；官方 Dify Extractor 插件同时提供完整 Markdown 和按格式组织的记录，例如 PDF 页、Excel/CSV 行。

来源：[知识库上传格式](https://dify.ai/blog/create-knowledge-in-dify-for-beginners)、[ExtractProcessor 源码](https://github.com/langgenius/dify/blob/main/api/core/rag/extractor/extract_processor.py)、[PDF Extractor 源码](https://github.com/langgenius/dify/blob/main/api/core/rag/extractor/pdf_extractor.py)、[Word Extractor 源码](https://github.com/langgenius/dify/blob/main/api/core/rag/extractor/word_extractor.py)、[Dify Extractor 插件](https://marketplace.dify.ai/plugin/langgenius/dify_extractor)、[MinerU 插件](https://marketplace.dify.ai/plugin/langgenius/mineru)。

### RAGFlow

**文件范围**：PDF、DOC/DOCX、PPT/PPTX、XLS/XLSX、CSV、TXT、Markdown、HTML、JSON、EPUB、EML/MSG、图片及多种代码文件；也有音频入口。文件分类、页面提供的配置和具体解析器支持范围需要分别看。

**实际处理**：Parser 按 PDF、Spreadsheet、Image、Email、Markdown、Text & Code、HTML、DOC、DOCX、PPTX、Audio 等类别配置。PDF 可以选 DeepDOC、Naive、Docling 等解析器以及已配置的模型服务。DeepDOC 的核查源码包含逐页文本质量判断、OCR、版面分析和表格处理，再汇总阅读顺序及文档级结构。Naive 是针对带文本层 PDF 的简单读取路径。

**OCR 与图片理解**：图片 OCR 与 Vision Enhancement 是独立开关。前者识别文字，后者生成图片描述。解析器面板还提供多栏检测、页眉页脚去除、页码范围等控制。MinerU 等服务需先配置，选择菜单本身不意味着服务已经部署。

**输出特点**：Parser 输出结构化对象数组，再由后续组件消费。它把解析与后续分块明确设为两个阶段，适合作为 DocuMind 的边界参考。

来源：[Parser 官方文档](https://ragflow.io/docs/v1.0.0/configure_parser_component)、[文件类型注册源码](https://github.com/infiniflow/ragflow/blob/9a81eddfd8ab9ad3a44f391e182c73dcd2936369/internal/utility/file.go)、[DeepDOC PDF 源码](https://github.com/infiniflow/ragflow/blob/9a81eddfd8ab9ad3a44f391e182c73dcd2936369/internal/deepdoc/parser/pdf/parser.go)。

### FastGPT

**文件范围**：核查主分支原有格式为 TXT、DOCX、CSV、XLSX、PDF、MD、HTML、PPTX、OFD；另由 anydoc 补充 DOC、WPS、DOCM、PPT、PPS、POT、PPTM、PPSX、PPSM、XLS、XLSM、XLSB、ODT、ODS、ODP、RTF、EPUB。新增格式属于核查主分支，不应据此推断旧部署已支持。图片、音频、视频入口另行区分。

**实际处理**：Worker 根据格式分派。DOCX 经 mammoth 转 HTML 再转 Markdown，并上传内嵌图片；XLSX 用 SheetJS 读取工作簿，可输出 CSV/Markdown 表格，处理合并单元格与显示格式；PPTX 走 Office 解析；anydoc 将补充格式转为 Markdown 与图片资产。

**PDF 的关键条件**：当前主分支普通路径使用 LiteParse WASM，明确设置 `ocrEnabled: false`。仅在 WASM 缺失或初始化失败时回退 PDF.js，不能把它当作内容质量不足后的 OCR 回退。

**增强路径**：勾选 PDF 增强解析后，可走自定义解析服务、SoMark、TextIn、Doc2X。未配置对应服务时仍回到系统解析。开源版具有接入接口，不代表自带这些服务的识别能力。

**输出特点**：常见响应为 `rawText`、可选 `formatText`、表格信息和来源元数据；普通 PDF 的内部页结构最终被整理成文本返回。

来源：[文件格式定义](https://github.com/labring/FastGPT/blob/1dedf6dcf75fbd23b86e11d19983a088c80e45d4/packages/global/common/file/constants.ts)、[Worker 分派](https://github.com/labring/FastGPT/blob/1dedf6dcf75fbd23b86e11d19983a088c80e45d4/packages/service/worker/readFile/index.ts)、[普通 PDF 路径](https://github.com/labring/FastGPT/blob/1dedf6dcf75fbd23b86e11d19983a088c80e45d4/packages/service/worker/readFile/utils/LiteParse/index.ts)、[增强解析分派](https://github.com/labring/FastGPT/blob/1dedf6dcf75fbd23b86e11d19983a088c80e45d4/packages/service/common/file/read/utils.ts)、[部署配置](https://doc.fastgpt.io/zh-CN/self-host/config/env)。

### AnythingLLM

**文件范围**：PDF、DOCX、PPTX、XLSX、ODT/ODP、TXT、MD、ORG、ADOC、RST、HTML、CSV、JSON、EPUB、MBOX，以及 PNG、JPG/JPEG、WEBP。另有若干音视频格式。核查的转换器注册表明确将旧 DOC 处理列为 TODO，不能因 DOCX 可用就推断 DOC 可用。

**实际处理**：独立 Collector 按扩展名调用转换器。DOCX 使用 LangChain DocxLoader；XLSX 使用 node-xlsx 读取工作表；PPTX/ODT/ODP 使用 officeparser；音视频入口的转换器走 Whisper 转写，不能推断为完整视频画面理解。

**OCR 的关键条件**：PDF 先尝试文本读取，只有返回的文档列表为空才调用 OCRLoader。OCRLoader 使用 tesseract.js，并支持配置识别语言。图片文件也可以直接走 OCR。

**局限**：根据上述触发分支推断，文字页与扫描页混合的 PDF，如果普通读取已经返回部分文本，扫描页可能不触发补充 OCR。最终 PDF 转换器把各页内容拼成 `pageContent` 字符串，没有把逐页定位作为最终主要输出保留。这是源码分析得到的风险，未用样本复现。

来源：[格式注册表](https://github.com/Mintplex-Labs/anything-llm/blob/master/collector/utils/constants.js)、[PDF 转换器](https://github.com/Mintplex-Labs/anything-llm/blob/master/collector/processSingleFile/convert/asPDF/index.js)、[OCRLoader](https://github.com/Mintplex-Labs/anything-llm/blob/master/collector/utils/OCRLoader/index.js)、[Collector 转换器目录](https://github.com/Mintplex-Labs/anything-llm/tree/master/collector/processSingleFile/convert)。

### MaxKB

**文件范围**：官方列出的通用知识库格式包括 Markdown、TXT、DOCX、PDF、HTML、XLSX、XLS、CSV，并支持自定义类型。不要将聊天图片理解节点的能力直接等同于通用知识库导入 OCR。

**实际处理**：核查的通用 PDF 处理器使用 pypdf 读取文本，依据字体大小推断部分标题，并利用目录/链接等原始信息；图片可提取为资产引用。DOCX 使用 python-docx 遍历段落、表格和图片；XLSX/XLS 使用 openpyxl/xlrd，可组织为 Markdown 表格。

**OCR 判断**：核查的通用 PDF 提取路径没有调用 OCR。它能把扫描页中的图片保存出来，不等于识别出图片内的文字。自定义工具、工作流或扩展可能增加识别能力，但不能据此宣称默认通用 PDF 导入已内置 OCR。

来源：[官方格式说明](https://maxkb.cn/price)、[PDF 提取源码](https://github.com/1Panel-dev/MaxKB/blob/2900bd8b5a18ed1e9e26a858e8f9501b729d8f94/apps/common/handle/impl/text/pdf_split_handle.py)、[通用格式处理器](https://github.com/1Panel-dev/MaxKB/tree/2900bd8b5a18ed1e9e26a858e8f9501b729d8f94/apps/common/handle/impl/text)。本文只分析这些文件中的提取逻辑，不讨论其分块逻辑。

### Open WebUI

**文件范围**：标准后端有 PDF、DOC/DOCX、XLS/XLSX、CSV、PPT/PPTX、EPUB、HTML、TXT/Markdown、XML/RST 和多种代码/配置文件的加载路径，部分依赖可选库；外接引擎可改变处理范围。slim 部署不能等同于完整部署。

**实际处理**：通过 Content Extraction Engine 选择提取后端。除默认 PDF 路径外，集成 Tika、Docling、MinerU、Mistral OCR、Azure Document Intelligence、PaddleOCR-VL、Datalab Marker 及外部接口。外部服务需要实际部署或配置鉴权。

**OCR 与结构**：Docling 集成可配置 OCR 引擎、语言、强制 OCR、表格模式；可选图片描述。源码接收 Markdown，并能结合 JSON 中的页信息恢复逐页 Document，避免仅按 Markdown 分隔符计算页码。

**图片入口条件**：官方说明，上传图片/视频通常作为媒体交给视觉模型；要送入提取引擎，还需配置支持的媒体 MIME 类型。不能把“引擎支持图片”与“上传入口一定调用引擎”合并判断。

来源：[提取引擎官方说明](https://docs.openwebui.com/features/chat-conversations/rag/document-extraction/)、[Docling 接入说明](https://docs.openwebui.com/features/chat-conversations/rag/document-extraction/docling/)、[加载器实现](https://github.com/open-webui/open-webui/blob/main/backend/open_webui/retrieval/loaders/main.py)。

## 3. 应按文件内容区分处理方式

下表是基于调研给 DocuMind 的设计建议，不表示所有项目已经完整实现。

| 文件类别 | 提取方式 | 应保留的结果 | 容易遗漏的内容 |
|---|---|---|---|
| TXT/Markdown/代码/配置 | 编码检测、解码、按格式读取 | 标题、段落、列表、代码、链接、原始顺序 | 过度清洗破坏缩进、表格和换行 |
| HTML | DOM 解析，按用途提取正文 | 标题、列表、链接、表格与图片引用 | 导航噪声；动态网页还需要渲染/抓取机制 |
| DOCX | 原生读取段落、样式、表格、图片 | 元素顺序、标题层级、表格、图片资产 | 只读 paragraphs 会漏表格；图片仍可能需要 OCR |
| DOC/RTF/ODT 等 | 对应格式解析器，必要时转换 | 正文及可获取的结构 | 不同格式不能仅改后缀后使用 DOCX 解析器 |
| XLSX/XLS/CSV | 工作簿/行列读取 | sheet、行列、表头、合并关系、值及显示形式 | 编号前导零、科学计数法、日期、公式与缓存值、嵌图 |
| PPTX/PPT | 原生对象读取；需要时渲染页做视觉识别 | slide 序号、文字、表格、备注与图片 | 只有截图的幻灯片、图表内部信息、对象阅读顺序 |
| 带文本层 PDF | 提取文本和坐标；按需要分析版面 | 页码、标题、阅读顺序、表格和图片 | 多栏乱序、页眉页脚、字体编码异常 |
| 扫描/乱码 PDF | 页面渲染、OCR、版面与表格识别 | OCR 文字、位置、页码、可获得的置信度 | 有少量文字不代表该页已完整读取 |
| 混合 PDF | 逐页/区域判断，组合原生提取和 OCR | 每页采用的来源及完整结果 | 只在整份文档为空时 OCR 会漏读 |
| PNG/JPEG/TIFF 等 | OCR；需要时增加视觉模型描述 | 文字、位置、图片资产，描述单独标记 | OCR 不解释流程箭头、曲线关系或图像语义 |
| EML/MSG/MBOX | 邮件容器解析，附件独立分派 | 发件人、时间、主题、正文、附件来源 | HTML 正文、重复引用、附件遗漏 |
| EPUB | 容器和章节读取 | 目录、章节顺序、正文、图片引用 | 按 ZIP 成员顺序拼文本会打乱阅读顺序 |

## 4. DocuMind 当前状态

本地核查路径：`backend/documind-L1-doc/src/main/java/com/documind/doc/parser/TikaDocumentParser.java`。

- 通过内容探测 MIME，并按白名单允许文本、CSV/Markdown/HTML、PDF、RTF、Word/Excel/PowerPoint 和 OpenDocument 等类型。
- 使用 Tika AutoDetectParser 和 BodyContentHandler 提取正文。
- PDF 明确设置 `NO_OCR`，并关闭内联图片提取。
- 图片 MIME 不在支持白名单内，上传前探测时会被拒绝。
- `parse()` 只返回 `String`。标题/表格/页码/坐标等信息即使底层能够提供，也没有作为独立结构暴露。
- TextCleanupUtil 清理 NUL、BOM、行尾空白与过量空行，不执行版面分析。
- 已有有界队列、超时、字符上限与空正文报错等基本控制；它们不解决内容识别和结构保真问题。
- 文档预览调用当前解析器重新读取文件，见 KnowledgeDocumentServiceImpl 的 preview/readContentAsString。
- 文档中虽然提到 MinerU，但核查的当前提取调用链没有接入该服务。

这里需要区分 Tika 的能力与当前封装的能力。Tika 本身可以集成 Tesseract OCR；当前没有 OCR，是这条应用路径明确关闭且没有配置相应处理，不是 Tika 只能读文本。[Apache Tika OCR 文档](https://cwiki.apache.org/confluence/spaces/TIKA/pages/109454096/TikaOCR)

## 5. 建议的提取边界

以下为建议流程，不描述现有实现，也不包含分块。

```mermaid
flowchart TD
    A[上传文件并保存原件] --> B[识别真实格式与文档特征]
    B --> C{选择提取路径}
    C -->|文本和 Office| D[按格式原生读取正文与结构]
    C -->|PDF| E[逐页检查文本质量和版面]
    C -->|图片| F[OCR 与所需的版面识别]
    E -->|可用文本层| G[提取文本与坐标]
    E -->|扫描或乱码页面| F
    D --> H[汇总有序文档元素和资产]
    G --> H
    F --> H
    H --> I[保留表格与公式并整理阅读顺序]
    I --> J[检查空页 漏页 乱码和失败项]
    J --> K[保存结构 JSON Markdown 和提取元数据]
    K --> L[预览与人工核对]
```

补充：复杂 PDF 即使有可用文本层，也可能需要版面/表格识别；Office 中的截图同样需要额外 OCR。应允许用户为特定文件选择增强解析或强制 OCR，自动判断只是默认策略。

建议统一结果至少包含：

- 文档级：原件引用、真实格式、解析器及版本、解析配置、成功/部分成功/失败状态和告警。
- 内容级：按阅读顺序排列的标题、段落、列表、代码、表格、公式、图片等元素。
- 定位级：来源支持时记录页码、坐标、slide、sheet、行列或章节路径；不支持的字段留空，不能编造页码。
- 表格：复杂合并单元格优先保留 HTML 或单元格结构，Markdown 作为简化展示。
- 资产级：图片和裁剪图引用；原文识别结果与模型生成的图片说明分开标记。
- 展示级：从结构结果生成 Markdown，供预览和其他功能使用。

这仍是提取结果。这里的元素边界由源文档的页面和结构决定，没有引入 token 长度、重叠窗口等分块规则。

## 6. 对 DocuMind 的实施取舍

**第一优先级：扫描件完整性和结果结构。** 保留现有 Tika 处理普通文件，增加图片/扫描 PDF 路径，PDF 采用逐页判断，统一保存结构结果。图片上传支持范围应由真正可用的解析器能力决定。

**第二优先级：复杂版面与表格。** 用 Docling、MinerU 等成熟引擎验证多栏、表格、公式、图片与定位信息，不在 Java 项目里自行重写整套识别模型。Docling 提供统一文档模型及来源定位；MinerU 以复杂文档转 Markdown/JSON 为主要用途。具体选择应由真实中文文档样本和部署成本决定，不能从功能清单推导效果排名。[Docling 文档模型](https://docling-project.github.io/docling/reference/docling_document/)、[MinerU 官方仓库](https://github.com/opendatalab/MinerU)

**第三优先级：扩展长尾格式与图片语义。** 根据实际上传量决定是否加入邮件、电子书、OFD、WPS 等格式；需要图表/流程图含义时增加视觉模型描述。不要因为某个库能识别扩展名就立即对外承诺完整支持。

可选路线：

| 路线 | 适用目标 | 代价与边界 |
|---|---|---|
| Tika + Tesseract | 快速补齐现有 Java 路径的基础 OCR | 需要外部 OCR 程序及语言包；仍需扩展输出，复杂结构效果待测 |
| Tika + Docling 服务 | 保留已有格式覆盖，增加结构化转换能力 | 增加独立服务与模型部署，按实际输入格式验证 |
| Tika + MinerU 服务 | 重点验证扫描 PDF、多栏、表格和公式 | 增加独立服务；吞吐、资源和不同模式的输出需要实测 |
| 可插拔商业解析 API | 希望减少本地模型运维 | 需评估按页成本、传输要求和接口输出是否保留定位 |

建议第一版只选择一个增强引擎，通过稳定的提取接口接入；无需同时部署全部候选引擎。

## 7. 提取阶段的验证样本

选取真实业务文档，至少覆盖：普通文字 PDF、纯扫描 PDF、混合 PDF、中文多栏文档、含截图的 DOCX、复杂表格 PDF、多 sheet/合并单元格 Excel、纯图片 PPT、带公式的文档，以及空白页和异常编码。

只评估提取本身：文字是否完整、数字是否正确、阅读顺序是否合理、表格关系是否保留、页码/坐标是否准确、图片资产是否可定位、失败是否显式呈现，以及时间与资源消耗。暂不使用问答正确率代替提取质量评价。

源码快照：FastGPT `1dedf6dcf75fbd23b86e11d19983a088c80e45d4`；MaxKB `2900bd8b5a18ed1e9e26a858e8f9501b729d8f94`；RAGFlow `9a81eddfd8ab9ad3a44f391e182c73dcd2936369`。Dify、AnythingLLM、Open WebUI 使用调研时官方文档和相应主分支文件，相关链接可能随之后提交变化。
