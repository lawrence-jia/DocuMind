# DocuMind 本地部署

在 DocuMind 根目录执行以下命令。启动器复用 Docker Desktop 中的 `documind-bench1000` 项目，DocReader、Java 后端和前端在宿主机上运行。日常启动不依赖外部测评目录。

```bash
./deploy/manage.py start
./deploy/manage.py status
./deploy/manage.py restart
./deploy/manage.py stop
```

- `start` 检查本地容器和已有数据卷，等待依赖健康，再依次启动 DocReader、Java 和 Vite。DocReader 必须通过带密钥的 gRPC 能力检查，并提供 PDF、DOC、DOCX 解析。可重复执行。容器缺失或挂载不匹配会报错，避免静默创建空库。
- `restart` 重启应用，保留运行中的数据库与中间件。`stop` 停止应用和这套依赖，保留容器、数据和网络。
- 管理员访问[管理中心](http://127.0.0.1:5181/admin)。普通用户访问[问答工作区](http://127.0.0.1:5181/chat)。账号取自现有数据库。管理员可在后台创建普通账号。
- 通过 `deploy/run/docreader.log`、`deploy/run/backend.log` 和 `deploy/run/frontend.log` 确认实际启动情况。后端日志中的数据库地址应以 `5433/documind_bench1000` 结尾。

## 问答多实例

升级时由 Flyway V23 新建问答 ID 序列 `rag_id_blocks`，保留历史 ID。多个实例共享该序列。恢复备份需同时恢复序列值，避免重新分配已经使用的 ID。

启动器默认只启动一个 Java 进程。`rag.cluster.enabled` 默认在本地部署配置中打开，单节点可直接运行。多节点部署时，各节点连接相同的 PostgreSQL、Redis、对象存储及 RocketMQ，保持模型、检索设置和时区一致。管理端配置保存在本机文件中，多节点需由部署流程同步配置。切换集群模式前应先让现有问答结束，再一起更新所有节点。

网关应关闭 SSE 缓冲，透传 `Authorization`，允许 `/rag/v3/resume` 和 `/rag/v3/stop` 路由到任意节点。首次提交使用唯一的 `requestId`，重试保留请求体。HTTP 409 时按返回的任务 ID 续传，HTTP 429 时遵循 `Retry-After`。详见[双实例验证](../docs/优化.md)。

## 配置与端口

| 组件 | 本机地址 | 说明 |
| --- | --- | --- |
| 前端 | 127.0.0.1:5181 | Vite 开发服务，代理到后端 |
| 后端 | 127.0.0.1:9090 | [存活探针](http://127.0.0.1:9090/api/documind/health/live) |
| DocReader | 127.0.0.1:50051 | Python gRPC 文档解析，仅监听本机 |
| PostgreSQL | 127.0.0.1:5433 | `documind_bench1000`，ParadeDB PG16 |
| Redis | 127.0.0.1:6380 | DB 0 |
| RustFS | 127.0.0.1:9010 / 9011 | S3 / 控制台 |
| RocketMQ | 127.0.0.1:9876 / 10909 / 10911 / 10912 | NameServer 及 Broker |
| 向量服务 | `https://api.siliconflow.cn/v1/embeddings` | `BAAI/bge-m3`，1,024 维 |
| 文本重排 | `https://api.siliconflow.cn/v1/rerank` | `BAAI/bge-reranker-v2-m3` |
| JEV 证据判定 | `127.0.0.1:3425/v1/chat/completions` | `openai-chat`，`workbuddy-ai/deepseek-v4.1-flash` |
| 对话和工具规划 | `127.0.0.1:3425/v1` | `workbuddy-ai/deepseek-v4.1-flash` |

`compose.yaml` 定义中间件，`application.yml` 定义 Spring、检索、模型和存储。两者读取同一份私有 `deploy/.env`。新工作区需根据 [变量模板](.env.example) 填写现有服务凭据并设置文件权限为 600。已有数据库以库中密码为准，修改 `APP_ADMIN_PASSWORD` 不会重置管理员密码。请勿分享凭据、日志或包含变量展开结果的 Compose 配置。

启动器只管理上述应用和五个 Docker 容器。对话网关由宿主机提供。系统诊断会请求 DocReader 的格式和 OCR 能力清单，模型推理需单独验证。

### 模型与并发

在私有 `deploy/.env` 中设置 `SILICONFLOW_API_KEY`，供向量和 BGE 重排接口使用。默认兼容模式的证据判定、回答与 Agent 规划经本机网关调用，读取 `CHAT_API_KEY`。

V8 的[部署配置](application.yml)让 JEV 和快速问答共用本机 WorkBuddyAI 网关及 `CHAT_API_KEY`。智能推理的生成模型由 Keel 独立加载，使用 `KEEL_MODEL=workbuddy-ai/deepseek-v4.1-flash` 和 `KEEL_MODEL_URL=http://127.0.0.1:3425/v1/chat/completions`。请在 Keel 进程环境中设置对应密钥，详见[接入说明](../docs/02-architecture/06-keel-agent.md)。

项目启动时不再自动读取用户目录的 `~/.config/documind/jev.properties`。如需复现历史 System One 实验，可以显式传入 `--spring.config.additional-location="file:$HOME/.config/documind/jev.properties"`。请同时配置协议、地址、模型及密钥，并在系统诊断中核对生效值。

JEV 会将相关查询、对话上下文或候选片段发给判定服务。批量处理前需确认语料可外发并核对额度。默认关闭跨请求合批，单次重排最多处理 20 条候选。快速问答可额外让 JEV 从最多 4 个宿主准备的证据片段中选择一个直接回答，JEV 只返回候选 ID，正文由本机从快照中组装。低置信度或复杂问题自动回到对话模型。

- 默认向量模型为 `bge-m3-1024`。客户端向 `/v1/embeddings` 发送文本数组，使用模型原生 1,024 维浮点输出。服务不接受 `dimensions` 参数，因此保留 `send-dimensions: false`。客户端仍逐条校验向量长度和数值。
- 文档向量化每批最多 64 条、64,000 个字符。单实例按 `ai.embedding-ingest-rpm` 和 `ai.embedding-ingest-tpm` 平滑发出请求，分别设为 1,500 次和 440,000 token 每分钟。先按文本的 UTF-8 字节数估算用量，再用响应中的 `usage` 修正下一批发送时间。缺少用量时沿用估算。设置为 0 可关闭对应限制。
- 以上参数只控制后台入库，在线查询和入库仍共享单实例的 8 个向量请求名额（`rag.limits.embedding`）。多实例共用同一账户时按实例分配额度，并给查询留出余量。遇到 HTTP 429，仅重试当前小批次，最多四次。在线查询、超时及其他 HTTP 错误不使用该重试策略。
- Flyway V24 将文档向量和检索补丁向量迁至 `vector(1024)`。如存在旧模型向量，迁移会中止以保护数据。先保留原始文档和标注、确认旧索引已安全退役，再迁移并重新入库。不同模型的旧向量不能通过填零或截断转换。
- 有多个候选时，优先使用 JEV 判断证据必要性。JEV 不可用或没有返回排序时，使用 BGE 重排，再失败时保留 RRF 顺序。BGE 请求设置 `return_documents=true`，`top_n` 为当前批次的候选数。系统按返回的索引和分数排序，引用正文取自本地分块。
- `rag.chat.jev-quick-answer-enabled=true` 时，简单且证据充分的快速问答会走 JEV choice 选择路径。`RAG_CHAT_JEV_QUICK_ANSWER_SIMPLE_ONLY=false` 才允许复杂问题尝试该路径，生产环境建议保持默认值。

本地配置启用检索诊断和动态补查。Flyway V26 将所有已有知识库默认设为 `STRICT_ABSTAIN`。管理员可在知识库编辑页单独开启[通用知识兜底](../docs/02-architecture/11-evidence-policy.md)。生成式知识库问答需要可用的 JEV 核验服务。问答并发上限为每个 JVM 8 个任务。双实例验证脚本单独限制为每个 JVM 4 个。

## 文档解析

首次部署时在仓库根目录执行 `(cd backend/docreader && uv sync --frozen)`，准备 Python 3.12 及以上版本的项目虚拟环境。宿主机安装 LibreOffice 并确保能找到 `soffice`。

OCR 按需安装。需要识别扫描页和图片文字时，在启动环境的 `PATH` 中提供 `tesseract`，并安装所需语言包（默认 `chi_sim` 和 `eng`）。未安装时，内置解析器在 `auto` 模式下保留正文和内嵌图片，跳过配图识别。遇到扫描页、单独上传的图片或强制识别请求时会提示缺少 OCR。

在 `deploy/.env` 设置 `DOCREADER_API_KEY`，可使用 `openssl rand -hex 32` 生成。直接填写十六进制值，Java 和 Python 共用该密钥。修改后通过 `./deploy/manage.py restart` 同步两端。统一启动时请保持 50051 端口空闲，无需另外启动 Docker 版 DocReader。

聊天附件和知识库上传默认按文件格式选择引擎。普通文本走 Java simple，PDF、DOC、DOCX 等格式走 DocReader builtin。遇到失败时先查看[系统诊断](http://127.0.0.1:5181/admin/system)中的文档解析状态、OCR 语言和 `deploy/run/docreader.log`。进程退出后可用 `./deploy/manage.py start` 单独补启缺失的服务。历史失败的文件需要重新上传。

## 管理端配置

在[系统诊断](http://127.0.0.1:5181/admin/system)中搜索模型、参数名或中文标签。管理员可以修改已有模型、JEV、检索、生成、记忆、并发、链路写入和文档处理参数。部署详情展示存储、基础服务、上传限制和索引维度。增加候选模型、切换向量模型或调整基础设施仍需修改部署配置。更换向量模型前先规划索引重建。

1. 选择 **保存草稿** 并核对修改项。所有管理员共享同一份草稿，版本冲突时需刷新后重新编辑。保存不会更改运行配置。
2. 在低流量时段选择 **应用配置**。启动器会重启 Java 后端，期间问答、上传可能中断。前端、数据库和中间件保持运行。启动器在 75 秒内检查存活探针。进程提前退出或超时会恢复上一版并保留草稿。存活检查不验证上游模型的密钥、协议和推理结果，应用后需用实际请求检查链路。
3. **撤回草稿** 丢弃所有待应用项。已应用的覆盖项可选择 **恢复默认**，然后保存、应用，重新使用部署文件里的值。密钥只显示配置状态，可单独替换或清空。

管理端只接受原有服务来源的路径变更。新增可信来源时，在 `deploy/.env` 设置 `SETTINGS_ALLOWED_ORIGINS`，填写逗号分隔的协议、主机及可选端口，例如 `https://models.example.com,http://127.0.0.1:12345`，然后执行 `./deploy/manage.py restart`。切换服务来源时需同时替换或清空原密钥。对外服务请使用 HTTPS。

此配置机制面向单机本地部署。通过 `./deploy/manage.py start` 启用，直接启动 JAR 时页面只读。`deploy/private/active.json` 保存生效覆盖项，`pending.json` 保存草稿，均优先于部署默认值。私有目录权限为 700，配置文件为 600，密钥在本机文件中按明文保存。该目录已由 Git 忽略，请勿上传或分享。操作日志只记录操作者、版本和修改字段名。手动恢复时请先停止应用并安全备份私有目录，再移走覆盖文件并重新启动。

## 更新

需要 Python 3、Docker Compose v2 或更高版本、JDK 17、Maven 3.9、Node.js 22.12 以上和 npm。已构建的应用可直接启动。更新代码后按需运行下列命令。

```bash
(cd backend && mvn -ntp -DskipTests package)
(cd frontend && npm ci && npm run build)
./deploy/manage.py restart
```

## 数据保护

PostgreSQL、Redis、RustFS 使用前缀为 `documind-bench1000_bench_` 的已有命名卷。原 Broker 将消息存放在容器内的 `/home/rocketmq/store`。日常启停使用上面的脚本。删除或重建 Broker 前需停机备份该目录。不要使用 `docker compose down` 代替 `stop`。

```bash
python3 -I scripts/backup.py backup
```

默认使用 `deploy/backup.json`，输出到 `.backups/bench1000/`，保留 14 天。在线备份只包含 PostgreSQL。需要同时备份对象存储时，先停止应用与 RustFS，再启动 PostgreSQL 并等待就绪。

```bash
./deploy/manage.py stop
docker compose -f deploy/compose.yaml --env-file deploy/.env start --wait postgres
python3 -I scripts/backup.py backup --full
./deploy/manage.py start
```

在仓库根目录执行 `python3 -I scripts/backup.py schedule` 可预览每日备份计划。加上 `--install` 后才会写入当前用户的 crontab，每天按宿主机本地时间 03:23 备份数据库。

恢复时优先选择隔离的数据库与对象卷。切换前的单独归档在 `.backups/switch-*/`，其中 `bench/` 保存原测评环境，`local/` 保存临时环境，两者分别附有 SHA256SUMS。切换归档包含私有配置，独立于定期备份的保留策略。
