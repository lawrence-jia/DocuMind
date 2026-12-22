# 快速回答与检索诊断

从 `POST /api/documind/rag/v3/chat` 发起问答。快速回答可省略 `mode` 或传 `QUICK`。以下按本机部署中的知识库问答讲解。直接对话和仅附件问答不做知识库检索。[智能推理](agent.md)复用检索实现，由 Keel 决定工具调用。

## 从查询到回答

| 环节 | 处理 | 排查入口 |
| --- | --- | --- |
| 查询 | 规范术语，按需借用历史补全指代。本机配置关闭额外意图路由 | [RetrievalPipeline](../backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/RetrievalPipeline.java) 的 `plan` 和追踪中的 `REWRITE` |
| 召回 | 对所选知识库做有范围约束的并行查询。向量通道找语义相近的表达，关键词通道找专名、版本号和配置键。扩展轮可加入实体通道 | [ParallelRecall](../backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/ParallelRecall.java) 和各库的 `vector`、`keyword`、`entity` 候选 |
| 融合 | 按名次计算加权 RRF。相同片段在两路均排名第一时，按默认权重得到 `0.7 / 61 + 0.3 / 61`。该值用于排序 | [RagRetrievalService](../backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/RagRetrievalService.java) 的 `fused` |
| 重排与选择 | 快速初查按融合顺序选择。扩展和补查可用 JEV、常规重排或融合顺序。折叠同一父块的候选，并核对发布版本和可见范围 | `ranking`、`reranked`、`collapsed`、`selected` |
| 送模 | 按预算从所选片段构建只读证据快照，固定引用编号。开启检索诊断时，将正常生成路径的快照 ID 和引用写入 `PROMPT` | [EvidenceBuilder](../backend/documind-L3-rag/src/main/java/com/documind/rag/prompt/EvidenceBuilder.java)、[RagPromptBuilder](../backend/documind-L3-rag/src/main/java/com/documind/rag/prompt/RagPromptBuilder.java) 和 `PROMPT.sent` |
| 发布 | 核对来源有效性、引用与回答。证据不足、核验失败和确认无依据分别处理 | [回答依据与兜底策略](evidence-policy.md) |

### 哪些问题会继续检索

`QUICK` 既是接口模式名，也是快速回答内部的首轮检索步骤。后续步骤记录在 `RETRIEVAL.rounds` 中。

1. **初查。** 动态补查开启且 JEV 可用时先走 `QUICK`。未发生通道降级的单查询可按相似度、通道一致度和词覆盖率统计放行。比较或总结等复杂问题受到额外限制。其余非空快照按需交给 JEV 判断。
2. **扩大召回。** 首轮证据不足时可执行 `EXPAND`。低相似度且低覆盖的首轮在允许规划时可直接转向新检索词。后续任一轮达到 `SUFFICIENT` 即停止搜集。固定查询或禁用 JEV 时走单次 `STANDARD`，非空结果为 `UNCHECKED`。关闭 `follow-up-enabled` 也只执行标准检索。
3. **按缺口补查。** [MinimalAgent](../backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/MinimalAgent.java) 可先规划 `PLAN_SEARCH`，再用 `SEARCH`、`READ` 或 `FINISH` 查缺失关系、精读本轮句柄对应的原文或选定证据。关闭 `minimal-agent-enabled` 仍可执行初始规划。默认初始规划外最多 4 步，每步精读最多 3 个片段。
4. **控制调用。** 资源压力取数据库、向量、JEV 和生成池中的最高值。低于 60% 时每批最多 3 个检索词，达到 60% 后至多进行一次初始规划、最多 2 个词，达到 85% 后跳过规划与工具。重复查询、无进展、证据高度重叠、资源或步数限制均可能停止补查。实际原因以 `stopReason` 为准。

### 模型能看到哪些证据

快速回答的 [RagChatProperties](../backend/documind-L3-rag/src/main/java/com/documind/rag/config/RagChatProperties.java) 中的默认值为 `topK=8`、`maxContextChars=24000`、`evidenceTokens=8192`、`maxInputBytes=65536`。片段数、码点、估算 token 和字节是不同约束。系统规则、问题、附件、包装及请求余量都会影响可容纳的正文。核对多跳问题时，应逐条检查最终引用中是否仍包含连接两个事实的实体、限定条件和时间。

在无历史、摘要和附件，证据充分且快照未截断时，简单问题可以尝试 [JevQuickAnswerService](../backend/documind-L3-rag/src/main/java/com/documind/rag/service/JevQuickAnswerService.java)。本机部署默认开启，最多提供 4 个候选，最小选择置信度为 0.80。JEV 返回候选标识，服务端从快照取连续原文、添加来源编号并复核来源。未选中时继续正常回答流程。该路径的追踪标识为 `jev-direct`。

## 失败定位

先在「链路管理」按 `taskId` 找到原任务，检查其模式、阶段耗时和错误。管理端回放按**当前**配置重新检索，缺少历史任务的会话、附件和运行负载。它不能复原智能推理的工具轨迹，也不会生成最终回答。

| 观察 | 下一步 |
| --- | --- |
| 标准片段从未出现 | 检查[发布版本](ingestion.md)、检索范围、有效期、分块开关和改写后的实体。用固定检索词隔离改写因素 |
| 召回命中，融合或重排后消失 | 对照各通道名次、重排结果和父块折叠。仅语义相似时查看向量距离，原始 BM25 分数不能解释为置信度 |
| `selected` 命中，最终引用缺少条件 | 复核原文偏移、父子块、快照预算及裁剪。核对 `snapshotId`，避免混用不同轮次的结果 |
| 证据齐全但回答错误 | 按主体、时间、单位、否定词和每条引用核对断言。快速回答查看 `GROUNDING`，智能推理查看 `AGENT` 中的核验记录 |
| 同义表述长期漏召回 | 先用独立样本验证，再按[反馈索引](feedback.md)预览修复。测评题与回归样本分开保存 |

[正式测评](../evaluation/README.md)分别报告前五召回、全部证据覆盖、有据正确和无答案断言。服务时延另见[任务与计时](chat-tasks.md)。
