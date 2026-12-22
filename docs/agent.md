# 智能推理与 JEV 核验

用户在[问答任务](chat-tasks.md)中选择 `AGENT`，并指定 1 至 6 个知识库。Keel 负责推理循环和会话记忆。DocuMind 负责限定可读范围、检索、维护本轮来源编号和核验答案。切换模式时不要假定 Keel 会读取快速回答的全部历史。

## 接入智能推理

1. 按[部署说明](../deploy/README.md)准备服务。确认 Maven 能解析 `com.keel:keel-client:0.1.0`，在仓库根目录执行 `mvn -ntp -f backend/pom.xml -Pkeel-agent -DskipTests package`。
2. 在 Keel 端登记 Agent 和回调地址。将下例写入仅服务进程可读的 `$HOME/.config/documind/keel.properties`。为 DocuMind 进程提供 Agent ID、访问 Keel 的服务令牌和 Keel 访问回调的独立令牌。

```properties
keel.host=127.0.0.1
keel.port=9095
keel.query-timeout=130s
keel.service-token=${DOCUMIND_KEEL_TOKEN}
keel.hooks.agent-id=${DOCUMIND_KEEL_AGENT_ID}
keel.hooks.port=9096
keel.hooks.token=${DOCUMIND_HOOK_TOKEN}
```

3. 使用 [application.yml](../deploy/application.yml) 启动打包后的应用，配置会自动导入上述文件。`9095` 是 Keel 的问答端口，`9096` 是 DocuMind 回调端口。[KeelAgentConfiguration](../backend/documind-L3-agent/src/main/java/com/documind/agent/KeelAgentConfiguration.java) 仅对 `127.0.0.1` 使用明文客户端连接。跨主机部署时需使用可信 TLS，并为回调配置 `keel.hooks.cert` 和 `keel.hooks.key`。
4. 检查 `GET /api/documind/rag/v3/modes`。普通构建或省略 `keel.hooks.port` 时只提供快速回答。接口反映模块是否装配，连通性和模型可用性需通过实际任务的追踪确认。

### 本机模型

DocuMind 的 JEV 与默认问答模型共用 WorkBuddyAI 的 `workbuddy-ai/deepseek-v4.1-flash` 和 `CHAT_API_KEY`。JEV 使用 `rag.jev.protocol=openai-chat` 和 `rag.jev.reasoning-effort=none`。智能推理的生成模型由 Keel 进程单独配置。要使用同一网关，在其运行环境中提供 `KEEL_MODEL_KEY`，其余参数示例如下。

```properties
KEEL_MODEL_URL=http://127.0.0.1:3425/v1/chat/completions
KEEL_MODEL=workbuddy-ai/deepseek-v4.1-flash
KEEL_REASONING_EFFORT=medium
KEEL_TEMPERATURE=0.7
KEEL_MAX_OUTPUT_TOKENS=16384
```

## 一轮推理怎样补查

[AgentHooks](../backend/documind-L3-agent/src/main/java/com/documind/agent/AgentHooks.java) 在启动时准备首批证据，随后按步骤构造上下文、接收工具请求和审核草稿。[AgentEvidence](../backend/documind-L3-agent/src/main/java/com/documind/agent/AgentEvidence.java) 复用[检索链路](retrieval.md)，跳过候选级 JEV 重排，判定由 [JevRouter](../backend/documind-L3-agent/src/main/java/com/documind/agent/JevRouter.java) 统一调度。

| 操作 | 约束 |
| --- | --- |
| 初查与 `search` | 初查最多接纳 8 条。补查可选 `hybrid`、`semantic`、`keyword`，单次最多接纳 4 条新证据 |
| `search_batch` | 每批 1 至 4 条子查询，并发读取后按固定顺序交替接纳。通常每条最多 3 段，3 条及以上时每条最多 2 段，整批最多 8 段。批次最长 35 秒，还受任务和回调期限限制 |
| 扩大召回 | 有初始线索、有向量检索且还留有下一跳空间时，语义查询或覆盖度、充分性不足的批次可扩至每条最多 4 段。只有合并后不降低各自上限的同类搜索才可自动合批 |
| `read`、`list_documents`、`read_document` | 围绕已有来源补读相邻段落，或先查可见文档再按文档标识精读。图谱查询 `query_knowledge_graph` 依赖知识库的图谱配置 |
| `assess` | 获取当前证据状态和纠偏反馈。调用本身不增加检索轮数 |

[RagRetrievalService](../backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/RagRetrievalService.java) 在重排后候选不足时，最多补回一条精确命中关键名称的片段。纯语义检索仍为空时，可保留一条距离最近的有效向量命中。距离上限取 `maxDistance` 和 `agentSemanticFallbackMaxDistance` 的较小值，后者默认 0.35，设成 0 可关闭这项保底。

每次提问最多检索 9 轮，记录 56 段来源，编号按追加顺序固定。工具输出上限为每次 36,000 字符、每段 8,000 字符。本机默认配置下，DocuMind 构建智能推理快照的上限为 400,000 字符、150,000 个估算 token 和 600,000 字节。实际送入模型的内容还受 Keel 和模型的上下文上限约束。

## JEV 何时介入

[JevDecisionPolicy](../backend/documind-L3-agent/src/main/java/com/documind/agent/JevDecisionPolicy.java) 默认给每轮智能推理 6 次判定预算。`rag.jev.agent-routing-enabled=false` 仅关闭智能推理的 JEV 路由。两种模式的发布要求见[回答依据与兜底策略](evidence-policy.md)。

1. `INTAKE` 检查证据是否充分、覆盖问题、相互一致并适合回答。`ANSWER_CANDIDATE` 表示可起草，`RESEARCH` 和 `DEEP_READ` 分别建议补查和精读。后续按需更新下一步方向。
2. 若首步无工具就交稿，服务端核对初始线索、附件、快照、时间与检索预算。仅在首判高置信且存在明确缺口时，按问题原文中的缺口检索或按来源补读。特定条件下可用原问题补做语义检索。`GAP_LOOKUP` 记录本地决策，统计远端 JEV 请求时排除该项，补查本身仍有耗时。
3. `ANSWER_VERIFY` 检查覆盖、事实、引用和误读。多来源或有疑点时在同一次响应内先返回 `check`，由 [ReviewAnchor](../backend/documind-L3-agent/src/main/java/com/documind/agent/ReviewAnchor.java) 核对定位信息和可见原文。缺证时可要求再查，已有关键证据却误读时可要求改答。前者要求剩余时间超过 25 秒，后者要求超过 18 秒且最多引导改写一次。
4. 最终提交时复核来源。只有同一快照和同一规范化草稿的通过记录可以复用。改答后按剩余预算执行 `FINAL_VERIFY`，未通过核验的草稿不能发布。初审与终审单次最多 14 秒。

## 配对验证

先用[封盘结果](../evaluation/README.md#两种模式的正式测评)和单题追踪核对证据、调用次数和时延。若需要在线对比两个已装配智能推理的实例，[compare_agent.py](../evaluation/compare_agent.py) 接收 `--ports 基准端口 候选端口` 和 `--kb-id 知识库ID`，从 `DOCUMIND_TOKEN` 或交互输入读取令牌。每端预热 1 题并测 20 题，共发出 42 次真实问答，每题可能多次调用模型。
