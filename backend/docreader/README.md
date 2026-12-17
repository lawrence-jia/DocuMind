# DocuMind DocReader（builtin 引擎）

Python 复杂文档解析服务，源码与 Java 主服务同仓库，独立构建 Docker 镜像。复用的 WeKnora 组件位于 `vendor/`，版本与许可证见 `vendor/NOTICE.md`。该服务只执行 builtin，Java 注册中心另外管理 simple、enhanced。

## 本机统一启动

DocuMind 的本地部署由 `./deploy/manage.py start` 管理，使用 `backend/docreader/.venv`，监听 `127.0.0.1:50051`。密钥取自 `deploy/.env`，安装和诊断方式见[部署说明](../../deploy/README.md)。下方 Docker 方式用于独立部署，请避免重复占用端口。

## 独立容器启动

从仓库根目录运行：

```bash
docker compose -f docker/docreader/docker-compose.yml up -d --build
```

这会从当前源码构建 `documind/docreader:3`。容器包含 Python、LibreOffice、Tesseract、中文/英文字库；以非 root 用户运行。镜像发布时由 CI 构建并推送私有仓库，生产部署拉取固定版本。

独立部署时，容器和 Java 客户端使用相同的 `DOCREADER_API_KEY`。使用后端开发配置时在 `backend/.env.local` 设置以下变量。

```dotenv
DOCREADER_ADDR=127.0.0.1:50051
DOCREADER_API_KEY=<替换为两端共用的随机值>
DOCREADER_TIMEOUT_SECONDS=300
DOCREADER_REVISION=3
```

Java 也运行在容器内时，加入同一个 `documind-internal` Docker 网络，地址使用 `docreader:50051`。端口默认只映射到宿主机回环地址，供本机开发使用；内网服务通信不需要公开端口。企业可将镜像部署为独立 Kubernetes Deployment，通过内部 Service 配置地址。

默认启用 gRPC 鉴权，未提供密钥时会拒绝解析请求。`DOCREADER_TLS=true` 用于连接已有 TLS 网关的 gRPC 地址；本镜像默认提供内部明文 gRPC。更换解析镜像/模型时更新 `DOCREADER_REVISION`，使旧提取缓存失效。

首次部署重构版本，后端通过既有 Flyway 流程执行至 V6：V4 将历史 tika/markitdown 选择迁移到 auto/builtin，V5 引入资源目录，V6 补齐块级来源与切块后图片任务；不会在运行中回退到旧解析器。未启用 builtin 时 simple 仍可独立处理文本。

## 协议与处理边界

协议唯一来源为 `proto/docreader.proto`。Java Maven 构建从它生成客户端；Python 生成文件保存在同目录。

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
uv sync
uv run python grpc_server.py
uv run pytest -q
```

修改 proto 后重新生成 Python 客户端：

```bash
uv run python -m grpc_tools.protoc -I proto --python_out=proto --grpc_python_out=proto proto/docreader.proto
```

生成器的 `docreader_pb2_grpc.py` 导入应保持为包内相对导入：`from . import docreader_pb2 as docreader__pb2`。Java 客户端由 Maven 自动生成。

默认预算：文件 50 MiB、PDF 500 页、图片总量 64 MiB、正文 200 万字符、两个解析工作进程。OCR 需要 Tesseract 的相应语言包；容器默认包含 `chi_sim+eng`。

知识库 PDF 默认在切块后通过独立任务执行图片 OCR，解析时仍保留扫描页图及页码；聊天临时附件保持即时识字。DocReader 3 提供实测 OCR 行框和指定 PDF 单页渲染，供 Web 原件高亮使用。部署步骤与模型选项见 [流水线补齐](../../docs/research/WEKNORA_PIPELINE_COMPLETION.md)。
