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

V8 使用本机 WorkBuddyAI 的 `workbuddy-ai/deepseek-v4.1-flash`。DocuMind 的 [application.yml](../../deploy/application.yml) 使用 `rag.jev.protocol=openai-chat` 和 `CHAT_API_KEY`，不自动导入用户目录的原生 JEV 配置。使用 `rag.jev.agent-routing-enabled=false` 可关闭智能推理的 JEV 路由。判定时机和阈值见[判断条件](07-jev-agent.md)。

### 智能推理的作答模型

Keel 进程独立读取以下环境变量，`KEEL_MODEL_KEY` 通过本机私有配置提供。请让服务使用同一个 WorkBuddyAI 网关。

```properties
KEEL_MODEL_URL=http://127.0.0.1:3425/v1/chat/completions
KEEL_MODEL=workbuddy-ai/deepseek-v4.1-flash
KEEL_REASONING_EFFORT=medium
KEEL_TEMPERATURE=0.7
KEEL_MAX_OUTPUT_TOKENS=16384
```

Keel 在一条 ReAct 轨迹中使用工具、历史、记忆和证据。JEV 只给出结构化判断，工具授权、来源范围和引用检查由宿主执行。

### 输入、输出与超时

- 智能推理每次允许 8,000 个 Unicode 码点，最坏占 16,000 个 Java 字符。快速问答、单次检索词和 Jev 初查仍限 2,000 个码点。长问题直接进入智能体，由模型提取简短检索词。
- Keel 默认模型按 `KEEL_MAX_INPUT_BYTES=262144` 限制消息与工具的总字节数，按 `KEEL_MAX_OUTPUT_TOKENS=16384` 限制单次生成。最后提交的回答统一受 `KEEL_MAX_ANSWER_CHARS=32000` 限制。输出预算不等于模型一定会生成的长度。
- Keel 单次模型调用上限为 90 秒，整个 Run 限 120 秒。DocuMind 的 `keel.query-timeout` 默认 130 秒，整个聊天任务默认 300 秒。调大 Run 时限后要同步检查这两个外层超时。任何阶段都受剩余时间约束。
- 上例采用 [V8 封盘测评](../../evaluation/README.md)的问答参数。JEV 证据判定独立使用 `reasoning_effort=none`。

本地部署可按 Keel 服务支持情况设置默认模型的推理参数。输出截断、请求超时和调用失败都会上报错误。缺少依据时按[知识库策略](11-evidence-policy.md)处理。早期实验见[首版故障复盘](../历史评测/agent-dm200.md)和[共享检索后的 DM200 对照](../历史评测/agent-shared.md)。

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
- 智能推理首轮使用 `searchFresh` 检索，JEV 查看该快照。后续各跳用原文中的实体名和待核实关系单独重排，已展示过的片段在重排前排除，区分知识库和发布版本。批量检索按子问题轮流接纳片段，列出各自命中的来源编号。已确认的中间证据保留在同一份来源列表中。
- 每次智能推理检索默认从前 40 个融合结果中保留前 18 个，另选最多 6 个候选，优先补足未覆盖的专名和条件，其余位置按 70% 归一化 RRF 分数和 30% 查询词覆盖率补足 36 个。远程重排的输入正文和标题合计最多 108,000 个字符；已通过重排阈值的多跳候选最多保护 5 条免受相对悬崖裁剪误杀。排队、请求与退避共用 5 秒预算，遇到 429 直接采用本地排序，冷却期间跳过远程重排。快速问答沿用原有重试策略。
- 两条路径共用 `RagPromptBuilder.evidenceBuilder` 的字节、字符和 token 预算。充分性判定与回答引用使用同一份编号快照。跨实例通过本轮任务保存选中片段、分数、关键片段标识及工具状态。每次恢复时检查知识库范围、有效时间和发布版本。

### V8 的多跳检索

DocuMind 按检索模式去重。同一句话用过 `hybrid` 后仍可改用 `semantic`，同模式下忽略大小写和连续空白。纯语义检索跳过关键词及实体两路查询。若重排有正常打分，但阈值过滤和精确名称保护后没有剩余候选，允许保留距离最近的一条原始向量命中。距离须同时满足全局上限和 `rag.chat.agent-semantic-fallback-max-distance`（默认 0.35，设为 0 关闭）。已有合格候选时维持原排序，仍排除已展示片段并校验可见性和发布版本。该距离是初始配置，尚未在全量题上校准。

已做过向量检索且初查有线索时，语义检索或首轮覆盖度、充分性有缺口的查询可扩大接纳额度。每个子查询最多接纳 4 段，合并 3–4 条时单批最多接纳 12–16 段。扩容前要求剩余空间至少能容纳本批和下一跳的 4 段，且总空位不少于 12 个。其余批次仍最多 8 段。子查询轮流接纳，整轮累计上限 56 段。36,000 字符的工具正文预算在本批来源间分配，保留每个编号对应的原文窗口。

同一步的 2–4 条独立单行 `search` 若同为混合或同为语义检索、请求上限相同，且合并不会降低各自接纳上限，`AfterLLM` 可将它们合为一次 `search_batch`。DocuMind 并发读取，按固定顺序更新证据和来源编号。混合工具、不同模式及精读保持原执行方式。Keel 的工具声明不变，避免多个工具回调同时覆盖同一份任务状态。

### 业务回调

DocuMind 校验登录、会话、选库和附件。图片先由 DocuMind 的视觉模型转为文字。回调实例通过 Redis 共享本轮业务数据，校验用户、Agent、会话、请求及运行 ID，任务结束后删除，超时自动过期。

| [Hook](../../backend/documind-L3-agent/src/main/java/com/documind/agent/AgentHooks.java) | DocuMind 的职责 |
| --- | --- |
| `OnRunStart` | 通过 `RetrievalPipeline.searchFresh` 执行首轮检索。有证据的请求按预算调用 JEV 评估首轮充分度、线索和焦点，fail-closed 回退至 `RESEARCH`。 |
| `BuildContext` | 冻结首轮消息前缀以保持 KV-cache 稳定，后续在工具输出末尾追加简洁的当前焦点与收敛提示。 |
| `BeforeLLM` | DocuMind 不注册旁路拦截，由 Keel 主循环驱动同一条完整轨迹。 |
| `AfterLLM` | 清洗工具参数并合并兼容的检索。只有新增证据后又提出近似重复的同模式检索时，才按预算判断是否提前收尾。提交前先做结构与引用校验。首轮有明确缺口且尚未用工具时，可[定向补查一次](07-jev-agent.md#v8-的补查与纠偏)。符合条件的初稿在预算内用一次 JEV 请求区分误读和证据缺口，最多纠偏一次。 |
| `ExecuteTool` | 检索与精读共享 `[来源1..56]`，按顺序追加。用 XML `<retrieval>` 返回新增原文。`search_batch` 并发执行 1–4 条子查询并交替接纳。重排后不足 3 条且还有空位时，最多保留一条在阈值下但精确命中未覆盖名称的候选。非取消类运行时异常返回 `<error code="TOOL_EXECUTION_ERROR">`。 |
| `FinalizeAnswer` | 重新校验快照与引用。复用语义审查结果时，证据快照和规范化答案摘要必须同时匹配。有据回答保留有效引用，未核实的草稿不发布。独立通用回答受[知识库策略](11-evidence-policy.md)控制。 |

SSE 先推送进度，校验后一次发送回答和来源。停止、断线续传与原文查看沿用原接口。管理端 `AGENT` 节点记录 Keel 运行 ID、业务工具顺序和引用数。尝试初查时，`extraData.jev` 记录路径、候选数和初查至判定的总毫秒数。启用检索诊断后可查看来源快照。

## 回归验证

先完成带模块的打包，准备 Docker、本地 Java 与可执行的 Keel Server JAR。在 DocuMind 根目录运行以下命令。

```sh
python3 scripts/verify-chat-cluster.py --keel-jar /path/to/keel-server-0.1.0.jar
```

脚本启动两台临时 DocuMind 实例、独立 Keel 进程及临时 PostgreSQL、Redis 和对象存储。使用可控模型响应，验证 Jev 单请求路由、证据不足时补查、异常回退、真实 gRPC 调用、跨实例续问、长期提案确认与撤销、用户与知识库隔离、引用、去重、取消、续传和 Keel 停机时的快速问答。运行结束自动清理。
