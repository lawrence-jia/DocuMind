# 用 Keel 进行知识库智能推理

[documind-L3-agent](../../backend/documind-L3-agent) 是可选模块。用户在同一条对话里逐轮选择模式。浏览器始终只连接 DocuMind。

| 模式 | 请求如何执行 |
| --- | --- |
| 快速问答 `QUICK` | 沿用现有的直接对话、附件和[知识库问答](04-rag-pipeline.md)流程，包括已有的检索补查。不会调用 Keel。 |
| 智能推理 `AGENT` | 选定 1 至 6 个知识库，可附带文件。Keel 管理会话、记忆和 ReAct 循环，按需回调 DocuMind 的检索、精读、证据判定工具。 |

## 接入

1. 请 Keel 管理员为部门签发服务令牌，并用 `POST /api/keel/agents` 登记 `departmentId` 和稳定的 `hookAddress`，保存返回的 `agentId`。同机示例为 `127.0.0.1:9096`。如果已有对应的 Agent 和令牌，直接复用。注册后即可使用。
2. 准备独立的回调令牌（例如 `openssl rand -hex 32`）。管理员通过 `PUT /api/keel/admin/hook-services` 写入同一组 `departmentId`、`hookAddress` 和回调 `token`。只在服务端保存两种令牌。
3. 让 Maven 能解析 `com.keel:keel-client:0.1.0`。使用带 `KeelClient(Channel, String, Duration)` 构造器的 SDK。若本地已缓存同版本旧包，需重新安装。需要从源码安装时，在 Keel 根目录执行 `./mvnw -pl keel-client -am install -DskipTests`。DocuMind 不依赖 Keel 源码目录。
4. 完成[常规部署准备](../../deploy/README.md)，从 DocuMind 根目录执行 `mvn -f backend/pom.xml -Pkeel-agent package`。在仓库外创建仅服务进程可读的 `keel.properties`，例如 `$HOME/.config/documind/keel.properties`。下列占位符通过环境变量提供。

```properties
keel.host=127.0.0.1
keel.port=9095
keel.query-timeout=130s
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

首轮及过程 JEV 审查默认随原生 `systemone` 协议启用，也可显式配置 `rag.jev.protocol=openai-chat` 使用结构化 JSON 兼容适配器（`systemone` 失败时绝不静默降级至 `openai-chat`）。所有概率校验、阈值、有界预算与 fail-closed 回退均由确定性策略模块 [JevDecisionPolicy](../../backend/documind-L3-agent/src/main/java/com/documind/agent/JevDecisionPolicy.java) 持有，不决定跳过 Keel 的 ReAct 循环。可在「系统诊断 → JEV 证据判定 → 智能推理JEV决策路由」单独关闭，按[运行配置流程](../../deploy/README.md)应用，也可设置 `rag.jev.agent-routing-enabled=false`。详见[判断条件和对照结果](07-jev-agent.md)。

### 智能推理的作答模型

智能推理只使用 Keel 配置的默认模型。Keel 的单一 ReAct 循环保留助手工具调用、工具结果、历史、记忆和当前证据，模型在同一条轨迹中决定继续检索或直接作答。DocuMind 不再另起 ChatClient，也不在最后一次推理时过滤工具消息。Jev 只提供首轮和最终答案的证据审查信号，循环是否继续由模型与证据 Hook 共同决定。

### 输入、输出与超时

- 智能推理每次允许 8,000 个 Unicode 码点，最坏占 16,000 个 Java 字符。快速问答、单次检索词和 Jev 初查仍限 2,000 个码点。长问题直接进入智能体，由模型提取简短检索词。
- Keel 默认模型按 `KEEL_MAX_INPUT_BYTES=262144` 限制消息与工具的总字节数，按 `KEEL_MAX_OUTPUT_TOKENS=16384` 限制单次生成。最后提交的回答统一受 `KEEL_MAX_ANSWER_CHARS=32000` 限制。输出预算不等于模型一定会生成的长度。
- Keel 单次模型调用上限为 90 秒，整个 Run 限 120 秒。DocuMind 的 `keel.query-timeout` 默认 130 秒，整个聊天任务默认 300 秒。调大 Run 时限后要同步检查这两个外层超时。任何阶段都受剩余时间约束。
- 本地测评为支持该参数的 Keel 默认模型设置 `KEEL_REASONING_EFFORT=none`，其他网关可留空。该参数不影响业务方提供的模型。

本地部署可按 Keel 服务支持情况设置默认模型的推理参数。输出截断、请求超时和调用失败都会上报错误。无可引用材料时沿用原来的证据不足提示。详见[首版故障复盘](08-agent-dm200.md)和[共享检索后的 DM200 对照](09-agent-shared.md)。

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

### 共享检索，独立决策

- 快速问答调用 [RetrievalPipeline.search](../../backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/RetrievalPipeline.java)。原有的快速召回、扩召回、`MinimalAgent` 规划和生成流程保持独立。
- 智能推理通过同一组件的 `lookup` 先执行一次完整首轮检索，Jev 直接查看该快照。后续只搜缺失线索，重排时带上原问题和已核实证据。补查会排除重复候选、保留关键中间证据并优先展示新命中。下一步由 Keel 决定。
- 两条路径共用 `RagPromptBuilder.evidenceBuilder` 的字节、字符和 token 预算。充分性判定与回答引用使用同一份编号快照。跨实例通过本轮任务保存选中片段、分数、关键片段标识及工具状态。每次恢复时检查知识库范围、有效时间和发布版本。

### 业务回调

DocuMind 校验登录、会话、选库和附件。图片先由 DocuMind 的视觉模型转为文字。回调实例通过 Redis 共享本轮业务数据，校验用户、Agent、会话、请求及运行 ID，任务结束后删除，超时自动过期。

| [Hook](../../backend/documind-L3-agent/src/main/java/com/documind/agent/AgentHooks.java) | DocuMind 的职责 |
| --- | --- |
| `OnRunStart` | 通过 `RetrievalPipeline.searchFresh` 执行首轮检索并做 **Boundary 1 (Intake)** 双信号 JEV 审查（`choice` + `noul`）。无论审查结果如何，都启动同一条 ReAct 轨迹，提供 `search`、`search_batch`、`list_documents`、`read`、`read_document`、`query_knowledge_graph`、`assess` 和 Keel 内置 `propose_memory` 工具。 |
| `BuildContext` | Step 0 冻结首轮用户消息前缀（KV-cache 稳定）；Step 1+ 保持前缀不变，在新增证据后执行 **Boundary 2 (Pre-Step Focus)** 复评并仅在末条非 `assess` 工具消息后追加简洁的 `[JEV 焦点]` 提示。 |
| `BeforeLLM` | DocuMind 不注册旁路拦截，由 Keel 主循环驱动同一条完整轨迹。 |
| `AfterLLM` | 两项职责：(1) 在 Keel `authorize()` 之前对畸形/别名工具参数做 flat-scalar 清洗，防止不必要的 `TOOL_INVALID` 失败；(2) 当模型准备收尾作答（0 tool calls）时执行 **Boundary 3 (Turn-Stopping Verification)** 两阶段审查（Stage 1 确定性结构/零工具拒答检查 + Stage 2 JEV 五问语义审查），必要时通过合成 `assess` 工具调用做有界纠偏或补查引导（至多 1 次）。 |
| `ExecuteTool` | 所有检索与精读工具共享**单调追加式证据台账**（`[来源1..56]` 编号永不重排、永不驱逐前跳证据），以紧凑 XML `<retrieval>` 返回新增原文；`search_batch` 并发执行 1–4 路子查询并按轮询交错准入；`ConfiguredReranker` 支持单批 40 条重排与 429 限流退避重试；非取消类运行时异常返回 `<error code="TOOL_EXECUTION_ERROR">`。 |
| `FinalizeAnswer` | 重新核对来源有效性与快照一致性。存在证据时必须有合法 `[来源N]` 引用并通过最终答案审查（复用 `AfterLLM` 同快照已通过的收据以避免重复调用）。引用越界、快照变化或审查失败时统一回退为安全提示。 |

SSE 先推送进度，校验后一次发送回答和来源。停止、断线续传与原文查看沿用原接口。管理端 `AGENT` 节点记录 Keel 运行 ID、业务工具顺序和引用数。尝试初查时，`extraData.jev` 记录路径、候选数和初查至判定的总毫秒数。启用检索诊断后可查看来源快照。

## 回归验证

先完成带模块的打包，准备 Docker、本地 Java 与可执行的 Keel Server JAR。在 DocuMind 根目录运行以下命令。

```sh
python3 scripts/verify-chat-cluster.py --keel-jar /path/to/keel-server-0.1.0.jar
```

脚本启动两台临时 DocuMind 实例、独立 Keel 进程及临时 PostgreSQL、Redis 和对象存储。使用可控模型响应，验证 Jev 单请求路由、证据不足时补查、异常回退、真实 gRPC 调用、跨实例续问、长期提案确认与撤销、用户与知识库隔离、引用、去重、取消、续传和 Keel 停机时的快速问答。运行结束自动清理。
