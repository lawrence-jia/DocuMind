# 用 Keel 进行知识库智能推理

[documind-L3-agent](../../backend/documind-L3-agent) 是可选模块。用户在同一条对话里逐轮选择模式。浏览器始终只连接 DocuMind。

| 模式 | 请求如何执行 |
| --- | --- |
| 快速问答 `QUICK` | 沿用现有的直接对话、附件和[知识库问答](04-rag-pipeline.md)流程，包括已有的检索补查。不会调用 Keel。 |
| 智能推理 `AGENT` | 选定 1 至 6 个知识库，可附带文件。Keel 运行 ReAct 循环和模型，按需回调 DocuMind 的检索、精读、证据判定工具。 |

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

## 一次请求

登录后调用 `GET /api/documind/rag/v3/modes` 查看当前实例启用的模式。`POST /api/documind/rag/v3/chat` 沿用原有鉴权与 SSE，新增可选 `mode`。省略或传 `QUICK` 保持旧请求指纹。续问带上第一次 `meta` 返回的 `conversationId`，每个新问题使用新 `requestId`。

```json
{"question":"两版手册里的延迟目标有何变化？","kbIds":["kb1","kb2"],"mode":"AGENT","requestId":"example-1"}
```

1. DocuMind 校验登录、会话、选库和附件，沿用现有任务去重、排队、截止时间及消息存储。图片先由 DocuMind 配置的视觉模型转为文字，文件存储地址不交给 Keel。
2. 第一次使用智能推理时调用 Keel 的 `CreateSession`。Redis 按 Agent、用户和 DocuMind 会话缓存 `sessionId`，每次使用续期 30 天，失效后重新申请。`Query` 只发 `userId`、`agentId`、`sessionId` 和原问题，`x-request-id` 使用服务端任务 ID。
3. [Hook](../../backend/documind-L3-agent/src/main/java/com/documind/agent/AgentHooks.java) 按本次任务注入指令和工具。上下文使用 DocuMind 的历史、摘要和本轮工具结果，避免重复引入 Keel 历史。临时上下文由多个实例通过 Redis 共享，绑定用户、Agent、会话、请求及运行 ID，结束时删除，超时自动过期。
4. `search(query)` 仅搜索本轮已选库，后续检索合并证据。`read(source, focus)` 仅精读模型已看到的编号，`assess()` 复用证据充分性判定。模型无法指定额外的库或文件。结果按输入预算生成带编号的证据快照。
5. 一次工具循环最多 4 步、合计 6 次工具调用。模型直接猜答时先触发检索。到达工具上限或引用需要修正时，最多追加一次同会话、无工具的收尾请求。最终核对来源有效性、快照和引用编号。没有证据、严格模式判定不足或修正失败时，返回无依据提示。回调缺失或执行失败时拒绝发布未经校验的回答。
6. SSE 先推送阶段进度，校验后一次发送完整回答和来源。停止、断线续传、原文查看和多实例接管复用现有接口。管理员可用 `taskId` 查询 `AGENT` 链路节点，核对 Keel 运行 ID、工具顺序及引用数。打开检索诊断后可比对来源快照。

## 回归验证

先完成带模块的打包，准备 Docker、本地 Java 与可执行的 Keel Server JAR。在 DocuMind 根目录运行以下命令。

```sh
python3 scripts/verify-chat-cluster.py --keel-jar /path/to/keel-server-0.1.0.jar
```

脚本启动两台临时 DocuMind 实例、独立 Keel 进程及临时 PostgreSQL、Redis 和对象存储。使用可控模型响应，验证真实 gRPC 调用、跨实例回调、请求去重、跨库隔离、引用、取消、续传和 Keel 停机时的快速问答。运行结束自动清理。
