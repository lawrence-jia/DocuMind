# 用 Keel 进行知识库智能推理

[documind-L3-agent](../../backend/documind-L3-agent) 是可选模块。用户在同一条对话里逐轮选择模式。浏览器始终只连接 DocuMind。

| 模式 | 请求如何执行 |
| --- | --- |
| 快速问答 `QUICK` | 沿用现有的直接对话、附件和[知识库问答](04-rag-pipeline.md)流程，包括已有的检索补查。不会调用 Keel。 |
| 智能推理 `AGENT` | 选定 1 至 6 个知识库，可附带文件。Keel 管理会话、记忆和 ReAct 循环，按需回调 DocuMind 的检索、精读、证据判定工具。 |

## 接入

1. 请 Keel 管理员为部门签发服务令牌，并用 `POST /api/keel/agents` 登记 `departmentId` 和稳定的 `hookAddress`，保存返回的 `agentId`。同机示例为 `127.0.0.1:9096`。如果已有对应的 Agent 和令牌，直接复用。注册后即可使用。
2. 准备独立的回调令牌（例如 `openssl rand -hex 32`）。管理员通过 `PUT /api/keel/admin/hook-services` 写入同一组 `departmentId`、`hookAddress` 和回调 `token`。只在服务端保存两种令牌。
3. 让 Maven 能解析 `com.keel:keel-client:0.1.0`。可使用内部制品库或已安装的 SDK。需要从源码安装时，在 Keel 根目录执行 `./mvnw -pl keel-client -am install -DskipTests`。DocuMind 不依赖 Keel 源码目录。
4. 完成[常规部署准备](../../deploy/README.md)，从 DocuMind 根目录执行 `mvn -f backend/pom.xml -Pkeel-agent package`。在仓库外创建仅服务进程可读的 `keel.properties`，例如 `$HOME/.config/documind/keel.properties`。下列占位符通过环境变量提供。

```properties
keel.host=127.0.0.1
keel.port=9095
keel.service-token=${DOCUMIND_KEEL_TOKEN}
keel.hooks.agent-id=${DOCUMIND_KEEL_AGENT_ID}
keel.hooks.port=9096
keel.hooks.token=${DOCUMIND_HOOK_TOKEN}
```

```sh
cd backend
java -jar documind-L4-app/target/documind-L4-app-0.0.1-SNAPSHOT.jar \
  --spring.config.location=file:../deploy/application.yml \
  --spring.config.additional-location="file:$HOME/.config/documind/keel.properties"
```

`9095` 是 Keel 的问答端口，`9096` 是 DocuMind SDK 的回调端口。同机明文只使用 `127.0.0.1`。跨主机时为 Keel 配置可信 TLS，使用证书匹配的主机名，并在 DocuMind 配置 `keel.hooks.cert` 和 `keel.hooks.key` 两个 PEM 文件路径。多副本共享 DocuMind 的 Redis、数据库和 Agent 配置，回调地址可以指向内部服务名。

普通 Maven 构建不包含 Keel SDK。即使打包了模块，省略 `keel.hooks.port` 也只提供快速问答。已启用但连接失败时，智能推理会明确报错，用户可自行切换模式。

### 可选的 Jev 首轮路由

已有原生 `rag.jev` 配置时可直接使用。部署配置也会读取本机 `~/.config/documind/jev.properties`。例如以下配置通过环境变量提供服务地址和密钥。使用服务实际返回的模型名，密钥只放在本机。

```properties
rag.jev.enabled=true
rag.jev.protocol=systemone
rag.jev.url=${JEV_URL}
rag.jev.api-key=${JEV_API_KEY}
rag.jev.model=jev-1.16
rag.jev.agent-routing-enabled=true
```

首轮路由默认随原生协议启用。可在「系统诊断 → JEV 证据判定 → 智能推理首轮路由」单独关闭，按[运行配置流程](../../deploy/README.md)应用。也可在文件中设置 `rag.jev.agent-routing-enabled=false` 并重启 DocuMind。管理端已应用的覆盖项优先。关闭后仍保留候选重排和 `assess`。`openai-chat` 兼容模式不额外发起生成请求来模拟原生路由。没有原生 Jev 仍可使用智能推理。详见[判断条件和对照结果](07-jev-agent.md)。

## 一次请求

登录后调用 `GET /api/documind/rag/v3/modes` 查看当前实例启用的模式。`POST /api/documind/rag/v3/chat` 沿用原有鉴权与 SSE，新增可选 `mode`。省略或传 `QUICK` 保持旧请求指纹。续问带上第一次 `meta` 返回的 `conversationId`，每个新问题使用新 `requestId`。

```json
{"question":"两版手册里的延迟目标有何变化？","kbIds":["kb1","kb2"],"mode":"AGENT","requestId":"example-1"}
```

### 会话与记忆

- **会话关联**　首次使用智能推理时，DocuMind 通过 `CreateSession` 向 Keel 申请 `sessionId`。[V25 迁移](../../backend/documind-L4-app/src/main/resources/db/migration/V25__bind_agent_session.sql) 给 `t_conversation` 增加 `agent_id` 和 `agent_session_id`。同一用户在该会话继续使用同一 Agent 时复用关联，切换 Agent 后重新申请。旧版仅存于 Redis 的关联不会自动导入。
- **短期记忆**　`Query` 只发送 `userId`、`agentId`、`sessionId` 和原问题。`x-request-id` 使用 DocuMind 任务 ID。一个问题只发起一次 Keel 运行。Keel 负责选择有效历史、裁剪输入、管理工具消息和提交成功轮次。
- **长期记忆**　Keel 默认召回该用户在该 Agent 下已确认的事实。用户明确要求记住偏好时，模型可调用 Keel 内置的 `propose_memory`。提案经 Keel 管理员确认后才成为长期事实。DocuMind 不另存偏好或执行记忆检索。
- **切换模式**　页面仍展示两种模式的完整对话和引用。快速问答沿用本地历史与摘要。智能推理不读取这份历史、不触发本地摘要，也不会把快速问答自动复制到 Keel。若问题依赖刚才的快速问答，请在本轮问题中明确相关信息。

### 业务回调

DocuMind 校验登录、会话、选库和附件。图片先由 DocuMind 的视觉模型转为文字。回调实例通过 Redis 共享本轮业务数据，校验用户、Agent、会话、请求及运行 ID，任务结束后删除，超时自动过期。

| [Hook](../../backend/documind-L3-agent/src/main/java/com/documind/agent/AgentHooks.java) | DocuMind 的职责 |
| --- | --- |
| `OnRunStart` | 按需初查与 Jev 判定。证据充分时保留 `search`、`read`，其余路径同时提供 `assess`。仅有部分证据时，初查片段须在完整检索后才能引用。所有路径保留 Keel 内置记忆提案工具。 |
| `BuildContext` | 只给当前问题补充附件文字和编号证据。保留 Keel 的历史、长期事实、工具消息及顺序。续问首步缺少本轮资料时，提醒先明确指代并重新检索。 |
| `ExecuteTool` | `search` 只搜索已选库，`read` 按当前编号精读，`assess` 判断证据充分性。 |
| `FinalizeAnswer` | 重新核对来源、快照和编号。无有效依据或引用越界时返回固定提示，回调缺失或失败时拒绝发布。 |

SSE 先推送进度，校验后一次发送回答和来源。停止、断线续传与原文查看沿用原接口。管理端 `AGENT` 节点记录 Keel 运行 ID、业务工具顺序和引用数。尝试初查时，`extraData.jev` 记录路径、候选数和初查至判定的总毫秒数。启用检索诊断后可查看来源快照。

## 回归验证

先完成带模块的打包，准备 Docker、本地 Java 与可执行的 Keel Server JAR。在 DocuMind 根目录运行以下命令。

```sh
python3 scripts/verify-chat-cluster.py --keel-jar /path/to/keel-server-0.1.0.jar
```

脚本启动两台临时 DocuMind 实例、独立 Keel 进程及临时 PostgreSQL、Redis 和对象存储。使用可控模型响应，验证 Jev 单请求路由、证据不足时补查、异常回退、真实 gRPC 调用、跨实例续问、长期提案确认与撤销、用户与知识库隔离、引用、去重、取消、续传和 Keel 停机时的快速问答。运行结束自动清理。
