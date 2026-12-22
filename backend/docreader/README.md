# DocuMind DocReader（builtin 引擎）

Python 复杂文档解析服务，源码与 Java 主服务同仓库，独立构建 Docker 镜像。第三方解析组件位于 `vendor/`，版本与许可证见[组件说明](vendor/NOTICE.md)。该服务只执行 builtin，Java 注册中心另外管理 simple、enhanced。

## 本机统一启动

DocuMind 的本地部署由 `./deploy/manage.py start` 管理，使用 `backend/docreader/.venv`，监听 `127.0.0.1:50051`。密钥取自 `deploy/.env`，安装和诊断方式见[部署说明](../../deploy/README.md)。下方 Docker 方式用于独立部署，请避免重复占用端口。

可通过环境变量 `DOCREADER_BUILD_REVISION` 提供本次部署的提交号。`GetInfo` 在未设置时返回空的 `commit_id`。

## 独立容器启动

先在当前终端设置 `DOCREADER_API_KEY`，再从仓库根目录启动独立容器。

```bash
docker compose -f docker/docreader/docker-compose.yml up -d --build
```

该命令从当前源码构建 `documind/docreader:3`。容器包含 LibreOffice、Tesseract 和中英文字库，端口只映射至宿主机回环地址。

Python 服务从 `DOCREADER_API_KEY` 读取密钥。独立启动的 Java 服务通过 Spring Boot 环境变量指定同一密钥和地址，见 [Java 变量模板](../.env.example)。本机统一启动由 `deploy/` 自动配置两端。

```bash
export RAG_DOCUMENT_PARSING_ADDRESS=127.0.0.1:50051
export RAG_DOCUMENT_PARSING_APIKEY="$DOCREADER_API_KEY"
```

Java 也在 `documind-internal` 网络内运行时，地址使用 `docreader:50051`。本镜像提供内部明文 gRPC，连接已有 TLS 网关时设置 `RAG_DOCUMENT_PARSING_TLS=true`。解析结果格式改变时同步更新 `rag.document.parsing.builtin-revision`，使旧提取缓存失效。

## 协议与处理边界

协议定义保存在 [docreader.proto](proto/docreader.proto)。Java Maven 构建从它生成客户端，Python 生成文件保存在同目录。

- `ListEngines`：返回当前环境可用格式、OCR 与语言。
- `ReadUpload`：首帧为文件描述与选项，其后为不超过 256 KiB 的文件分片；Java 当前使用 64 KiB。Python 临时落盘后解析，返回一个正文/定位头和逐个图片帧。
- `GetInfo`：服务构建标识。
- 标准 gRPC health service：供容器与集群健康检查。

上传流、解析进程、结果流共享调用取消与截止时间。每次解析有独立进程组，取消/超时会回收子进程与临时目录。传输流式化不代表底层 PDF/Office 库不需要完整文件；仍实施文件、页数、解压、像素与输出预算。

PDF 按页判断原生文本/扫描件，原生页保留文字，扫描页渲染后 OCR。OCR 在返回 Java 之前完成；`ocr_mode=always` 强制 PDF 全页识别，`off` 明确关闭识别。图片资产保留在统一结果中，Java 负责表格规整、图片持久化/引用替换和最终 hash/锚点绑定。

## 格式与限制

- PDF、DOCX、XLSX/XLS、PPTX、EPUB、HTML/MHTML、XMind、PNG/JPEG/GIF/BMP/TIFF/WebP。
- DOC/PPT 的旧格式转换依赖 LibreOffice；能力接口按实际依赖公布。DOC 转 DOCX 后复用 DOCX 解析，PPT 使用上游的 PPTX 转换链。
- TXT/Markdown/CSV/JSON 也可显式交给 builtin；默认路由使用 Java simple。TSV/JSONL 由 simple 处理。
- DOCX/Excel 图片、PDF 页面/嵌入图片 OCR；不能承诺所有向量图、厂商私有图片容器或复杂跨页表格均能完整还原。
- OCR 是文字识别，不包含通用图像语义描述或 ASR。音视频不在本次文档提取范围内。
- Java 对没有来源范围的 DOCX/PPTX/EPUB，参考原件结构补齐可验证的定位；不为不可靠匹配生成假页码/坐标。

## 本地开发与验证

```bash
cd backend/docreader
uv sync --frozen
uv run pytest -q
```

修改 proto 后，在同一目录重新生成 Python 客户端。

```bash
uv run python -m grpc_tools.protoc -I proto --python_out=proto --grpc_python_out=proto proto/docreader.proto
```

生成器的 `docreader_pb2_grpc.py` 导入应保持为包内相对导入：`from . import docreader_pb2 as docreader__pb2`。Java 客户端由 Maven 自动生成。

默认预算：文件 50 MiB、PDF 500 页、图片总量 64 MiB、正文 200 万字符、两个解析工作进程。OCR 需要 Tesseract 的相应语言包；容器默认包含 `chi_sim+eng`。

本机 `rag.document.multimodal.enabled=false`，内置引擎在解析阶段处理扫描页。开启图片增强后，知识库可将 PDF 图片 OCR 推迟到切块后的独立任务，聊天附件仍在解析时识别。流程见[文档入库](../../docs/02-architecture/03-document-pipeline.md)。
