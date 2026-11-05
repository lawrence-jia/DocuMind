# DocuMind Backend

Java 17、Spring Boot 3.5.7、MyBatis-Plus、Sa-Token、PostgreSQL/pgvector、Redis/Redisson、RocketMQ 与 S3 兼容对象存储。

项目沿用 L1～L5 五层业务架构，L0 是公共地基。模块说明与依赖图见 [架构文档](../docs/structure/architecture.md)，RAG 骨架的源码阅读说明见 [RAG 基础框架](../docs/rag-framework.md)。

| 模块 | 职责 |
|---|---|
| documind-L0-foundation | 通用基础设施 |
| documind-L1-repository | 文件、向量、Embedding 与 Chat 模型协议 |
| documind-L1-doc | 文档解析及分块 |
| documind-L1-identity | 登录及用户身份 |
| documind-L2-kb | 知识库业务 |
| documind-L3-rag | RAG 检索、Prompt、会话与任务持久化，生成编排待接入 |
| documind-L4-console | 管理配置与聚合 |
| documind-L5-app | 启动装配 |

在仓库根目录编译启动模块及其依赖：

```bash
mvn -B -ntp -f backend/pom.xml -pl documind-L5-app -am -DskipTests compile
```

本轮 RAG 框架的定向测试：

```bash
DOCUMIND_TEST_JDBC_URL=jdbc:postgresql://localhost:5432/documind \
mvn -B -ntp -f backend/pom.xml -pl documind-L3-rag -am \
  '-Dtest=RagRetrievalServiceTest,RagPromptBuilderTest,RagFrameworkWebTest,RagFrameworkWiringTest,KnowledgeBaseCatalogTest,KnowledgeResourceLifecycleTest#sharedCatalog*' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

会话/任务持久化及现有 L3 回归的 50 项定向测试：

```bash
DOCUMIND_TEST_JDBC_URL=jdbc:postgresql://localhost:5432/documind \
mvn -B -ntp -f backend/pom.xml -pl documind-L3-rag -am \
  '-Dtest=RagPersistenceIntegrationTest,ConversationControllerWebTest,RagPersistenceWiringTest,RagFrameworkWebTest,RagFrameworkWiringTest,RagPromptBuilderTest,RagRetrievalServiceTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

数据库测试使用随机 schema，结束后回收；未提供 JDBC 环境变量会跳过相应用例，不算数据库验证通过。

旧库需先执行 `docs/database/migrations/20261103_rag_conversations.sql`，增加任务表和引用快照列。迁移可重复执行，但不会由应用自动应用；2026-11-03 已在备份后应用到本机 documind.public，其他环境仍需单独执行。

运行配置以 `documind-L5-app/src/main/resources/application.yml` 为准。默认服务端口 9090、上下文路径 `/api/documind`。数据库升级顺序见 `docs/database/migrations/` 及各知识库流程文档。

单知识库聊天闭环已接通：POST `/rag/v3/chat` 使用 JSON 并返回 SSE，依次复用任务登记、检索、Prompt、配置驱动 ChatClient 和回答/引用落库；POST `/rag/v3/stop` 支持归属校验与幂等停止。前端已对接选库、来源、历史状态及错误恢复。该版本已在隔离 PostgreSQL 和可控模型下进行浏览器验收；未调用真实 API，未替换本机正在运行的后端或前端容器，使用业务环境仍需重启/重新部署。

## 基础管理闭环（迁移 Ragent）

操作审计、意图树及问答路由、样例问题、普通用户资料/改密和消息反馈的接口、迁移顺序与异步语义见 [管理能力迁移说明](../docs/management-migration.md)。旧库需执行 `20261105_management_features.sql`；本轮没有自动执行 SQL 或重启已有后端。意图配置位于 `rag.guidance`，默认开启澄清；参考 `application-management.example`，不替换已有 `rag` 根节点。

## 知识图谱（迁移 Ragent）

采用 Ragent 的共享 LightRAG + Neo4j 方案：文档完整分块发布后，将文档分块拼接提交 LightRAG；整文档及知识库删除同步清理图谱。管理端沿用全图、知识库和文档范围、实体搜索与 G6 展示，在线问答可选择启用图谱召回并与向量证据进行 RRF 融合。移植代码保留 Apache-2.0 许可头，参考项目许可证随附于 [docker/graphrag/LICENSE](../docker/graphrag/LICENSE)。

### 启用

1. 将 `docker/graphrag/.env.example` 复制为同目录 `.env`，填写 Neo4j、PostgreSQL、LLM 和 embedding 参数；LightRAG 使用独立 `documind_graph` 数据库，预先创建并启用 pgvector。图谱模型和向量空间独立于业务知识库，但实际输出维度必须与 `EMBEDDING_DIM` 一致。
2. 启动共享图谱服务：

```bash
docker compose --env-file docker/graphrag/.env -f docker/graphrag/docker-compose.yml up -d --build
```

3. 将 [application-graph.example](documind-L5-app/src/main/resources/application-graph.example) 的 `rag.graph` 合并到运行配置。`GRAPH_TYPE=lightrag` 接通图谱写入和管理浏览；`GRAPH_RETRIEVAL_ENABLED=true` 另外启用在线图谱召回。后端地址为 `GRAPH_BASE_URL`，可选密钥 `GRAPH_API_KEY` 与容器 `LIGHTRAG_API_KEY` 一致。示例不会自动加载，配置后需重启后端。
4. 新文档完整处理后自动提交图谱；已有文档可重新分块，或调用管理员接口 `POST /admin/kg/documents/{docId}/sync` 回填。HTTP 202 仅表示受理尽力同步请求，不代表远端已处理成功；进度可查看 LightRAG。

Compose 只向本机回环暴露 LightRAG、Neo4j Browser/Bolt。开发模板沿用参考项目的 `latest` 默认值，生产部署应固定为你验收过的标签；本次未启动容器、未运行测试/构建，也未进行真实模型调用。

### 参考行为及本地适配

- 共享实例维护全图，知识库和文档是来源筛选，不是独立 workspace 或租户隔离。图谱管理接口仅允许管理员；在线问答只保留当前所选知识库的有效文档来源，不采用跨库补充结果。
- 同步沿用 best-effort：图谱失败记录日志，不回滚已成功的分块/向量；没有自定义快照状态表、1 MiB 上限或 `unknown` 构建门槛。
- 单块编辑/删除不会像整文处理一样自动刷新图谱，这是参考实现的限制；需要整文重建或显式同步。图谱不提供强一致保证、持久重试或精确分块来源。
- 图谱证据沿用文档级语义，与向量证据的真实分块区分；不把 LightRAG 的 reference ID 当作业务 chunk ID，不把图谱排名分数当余弦距离。
- 全新安装不需要图谱业务表迁移。若曾执行旧自定义快照迁移，可在确认不再使用后手动执行 [旧快照清理脚本](../docs/database/migrations/20261105_knowledge_graph.sql)，仅移除该旧实现的触发器、函数和状态表，不操作 Neo4j/LightRAG 数据；本次未执行。

## 配置聊天模型

本机 `application.yml` 已增加默认禁用的 `ai.chat` 配置。版本库中的 [application-chat.example](documind-L5-app/src/main/resources/application-chat.example) 提供可复制配置；其他环境需将其 `ai.chat` 合并到现有 `ai` 下，不能直接覆盖 Embedding 配置。该 example 文件不会被 Spring Boot 自动加载。

支持的环境变量也列在 [.env.example](.env.example)：

| 变量 | 含义 |
|---|---|
| CHAT_MODEL_ENABLED | 填好地址和模型后设为 true；默认 false，不隐式调用外部服务 |
| CHAT_MODEL_ID | 后端模型别名，默认 custom-chat |
| CHAT_PROTOCOL | 当前支持 openai-compatible，即 Chat Completions 文本流协议 |
| CHAT_API_BASE_URL | API 基础地址，通常含 `/v1`；客户端追加 `/chat/completions`，不要填完整接口路径 |
| CHAT_MODEL_NAME | 服务端实际模型名，不是后端别名 |
| CHAT_API_KEY | 可选原始密钥；客户端添加 Bearer 前缀，本地免密服务可留空 |

可在 `ai.chat.candidates` 配置多个模型，由 `ChatRequest.modelId` 精确选择，未知、禁用或重复 ID 明确失败，不回退其他模型。`default-model` 供后续 L3 编排选择，当前 `newCall` 仍需显式模型 ID。

API Key 只放入本地私有配置或环境变量，不填入示例或提交 Git，不进入 JSON/Gson/toString。本机未跟踪的 `application.yml` 已通过 `spring.config.import` 显式导入 `/Users/lawrence/Desktop/DocuMind/backend/.env.local`（按 properties 格式读取），因此本机可只填该文件并重启后端；不需要手动 export，也不受 IDE 工作目录影响。其他机器需调整该本地导入路径，或将变量导入后端进程；Spring Boot 本身不会自动搜索 `.env.local`。文件使用 `key=value`，不加 `export` 或 shell 引号。本轮没有填写真实密钥、启用外部模型、发起付费调用或重启后端。

每个模型可设置连接/读取/总超时，默认 10/60/240 秒；`max-tokens-field` 可选 `max_tokens`（默认）或 `max_completion_tokens`。默认单事件 256 KiB、总流 8 MiB。客户端关闭重试与重定向，取消会关闭底层连接，用户取消与超时分别处理；正常结束要求 stop 与 [DONE]，提前断流、截断、工具调用、拒绝、错误事件均不伪报成功。

第一版只支持 Chat Completions 文本 SSE，不支持 Responses API、多模态、工具执行、Ollama 原生 NDJSON 或任意自定义协议。兼容服务可通过更换 url/key/model 接入，其他协议应新增 `ChatProtocolAdapter`，不改 L3 业务。

定向验证：2026-11-04 新增客户端 34 项测试通过，现有 Embedding 17 项与 L3 50 项回归也通过，共 101 项、0 跳过；L5 及依赖编译通过。仅使用本地可控 HTTP 和隔离 PostgreSQL，未进行真实供应商或浏览器联调，未运行全量测试。

```bash
mvn -B -ntp -f backend/pom.xml -pl documind-L1-repository -am '-Dtest=ConfiguredChatClientTest,OpenAiCompatibleChatAdapterTest,EmbeddingContractTest,EmbeddingModelRegistryTest' -Dsurefire.failIfNoSpecifiedTests=false test
```
