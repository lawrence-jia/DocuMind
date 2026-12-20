# 智能推理如何用 Jev 审查证据

本文记录 DocuMind Agent 的 Jev 审查设计。Jev 提供结构化证据判断，宿主代码校验返回值，Keel 管理会话、长短期记忆和单一 ReAct 工具循环。Jev 不生成检索词，不决定是否跳过循环，也不替代最终答案校验。配置及开关见[接入说明](06-keel-agent.md#可选的-jev-首轮路由)。

## 两份参考实现

以下链接固定到本次阅读的源码版本。参考项目的共同点是让模型提供结构化判断，让宿主代码决定是否继续执行。

| 参考代码 | 采用的原则 | 在 DocuMind 中的实现 |
| --- | --- | --- |
| [jev-harness 的判定规则](https://github.com/TypeSafeAI/jev-harness/blob/a2eafb98380b8e2a35f2b3a3fb780c83e99f5c8e/src/contract/decide.ts) | 模型提交证据和概率，宿主严格校验范围与一致性。 | 每个 `noul` 必须存在，分数必须位于 0 到 1。格式错误只记为 `INVALID`，不会授权提前回答。 |
| [jev-harness 的提案审查](https://github.com/TypeSafeAI/jev-harness/blob/a2eafb98380b8e2a35f2b3a3fb780c83e99f5c8e/src/contract/review.ts#L126) | 多个独立问题共用一次请求，避免把判断逻辑散落在业务代码中。 | 一次批量审查证据完整性、条件覆盖、事实一致性和材料必要性。 |
| [Rust Keel 的选择器](https://github.com/codejunkie99/keel/blob/5cef4569e7f850a3b85dc998cc64c64e944c80a0/crates/jev-core/src/lib.rs#L320) | 同时审查整组证据和每个候选材料，低把握时沿用安全路径。 | JEV 只返回 `ANSWER_CANDIDATE`、`RESEARCH` 或错误状态。它不生成检索词、知识库 ID、调用参数或答案。 |
| [Rust Keel 的循环](https://github.com/codejunkie99/keel/blob/5cef4569e7f850a3b85dc998cc64c64e944c80a0/crates/dsh/agent-loop/src/agent.rs#L876) | 保留完整工具轨迹，由模型决定继续检查还是回答。 | DocuMind 始终启动同一条 ReAct 轨迹，模型可以按需继续 `search` 和 `read`。Jev 不设置搜索轮次上限。 |

## 请求路径与三边界设计

1. [AgentHooks](../../backend/documind-L3-agent/src/main/java/com/documind/agent/AgentHooks.java) 在自有 Java Keel 骨架上启动统一 ReAct 轨迹并绑定 8 个渐进式工具（`search`、`search_batch`、`list_documents`、`read`、`read_document`、`query_knowledge_graph`、`assess`、`propose_memory`）。
2. [AgentEvidence](../../backend/documind-L3-agent/src/main/java/com/documind/agent/AgentEvidence.java) 通过 `RetrievalPipeline.searchFresh` 执行无 `gapContext` 污染的独立召回与重排，并维护单调追加式证据台账（上限 56 条，`[来源1..N]` 永不重排、永不驱逐前跳证据）。
3. [JevRouter](../../backend/documind-L3-agent/src/main/java/com/documind/agent/JevRouter.java) 与纯确定性策略类 [JevDecisionPolicy](../../backend/documind-L3-agent/src/main/java/com/documind/agent/JevDecisionPolicy.java) 共同执行三个有界 JEV 决策边界（单轮硬预算 6 次 JEV 调用，每次产出 `DecisionReceipt` 审计收据）：
   - **Boundary 1 (Intake)**：在 `OnRunStart` 对首轮证据一次发起双信号审查：`choice(select: answer_now|search_more|deep_read|escalate)` + `noul(sufficient, coverage, consistent, fit_answer)`；严格校验 `choice === argmax`、概率和 `|sum - 1| <= 0.01` 与最小边际 `margin >= 0.05`，仅双信号均过关时输出 `ANSWER_CANDIDATE`。
   - **Boundary 2 (Pre-Step Focus)**：在 `BuildContext`（检索第 2、4 轮且证据版本递增时）复评当前焦点（`ANSWER` / `DEEP_READ` / `RESEARCH`），在保持 Step-0 前缀字节级稳定（KV-cache 友好）的前提下，仅于最新非 `assess` 工具输出末尾附注简洁焦点提醒。
   - **Boundary 3 (Turn-Stopping Answer Verification)**：在 `AfterLLM`（模型停止调工具准备作答时）先做 Stage 1 确定性结构审查（空回答、引用越界、零工具首轮拒答拦截、推理中文档撤回快照保护），再做 Stage 2 五问语义审查 `noul(addresses_task, evidence_supports, missing_evidence, bad_citation, kb_has_answer)`（视窗最多 44 条 / 64,000 字符，自动优先囊括全部被引用 `[来源N]` 编号；当 Intake 已判定 `RESEARCH`/`DEEP_READ` 且模型 0 工具提前收尾时启用更严门槛）。未通过时通过合成 `assess` 工具调用做至多 1 次有界纠偏或补查引导，并同步翻转 `task.focus`。
4. [JevDecisionClient](../../backend/documind-L1-repository/src/main/java/com/documind/repository/rerank/JevDecisionClient.java) 保留原生 `systemone` 路径 `select(...)` 不变，新增 `evaluate(...)` 同时支持原生 `systemone` 与显式配置的 `openai-chat` 结构化适配器（绝不从 `systemone` 静默降级）。响应缺字段、越界或不一致时统一 fail-closed 为 `INVALID` / `RESEARCH`。
5. `FinalizeAnswer` 复用同一快照完成最终来源重验与引用校验；若 `AfterLLM` 已在同一快照通过验证则复用收据避免重复 JEV 调用。

## 决策与回退

| `AGENT.extraData.jev.route` | 进入条件 | 作用 |
| --- | --- | --- |
| `ANSWER_CANDIDATE` | `select == answer_now`（满足 `confidence >= 0.35`、`margin >= 0.05`）且 `sufficient`、`coverage`、`consistent`、`fit_answer` 均达到 `0.80` | 焦点设为 `ANSWER`，提示模型核对后直接带引用作答，仍保留工具能力。 |
| `DEEP_READ` | `select == deep_read` 且校验通过 | 焦点设为 `DEEP_READ`，引导模型优先用 `read(context=2)` 精读相邻分块。 |
| `RESEARCH` | 任一必检维度未达阈值或 `select == search_more` | 焦点设为 `RESEARCH`，引导模型拆解实体与多跳链条继续检索。 |
| `EMPTY`、`INVALID`、`UNAVAILABLE`、`BUDGET_EXHAUSTED` | 无材料、响应格式非法、服务不可用或超出单轮 6 次预算 | fail-closed 回退至 `RESEARCH`，不授权提前收尾。 |

审查结果须是完整的 `noul` 对象，每项分数必须位于 0 到 1。宿主只在四类审查都达到 0.80 时记录 `ANSWER_CANDIDATE`，不因此裁剪证据或提前结束循环。

`jev.passages` 是初查候选数，`jev.elapsedMs` 含初查与审查耗时。最终答案审查使用同一份 contexts。存在证据时至少需要一个合法引用。一个证据也没有时允许零引用，但不能出现越界或损坏的引用标记。启用 `logging.level.com.documind.agent.JevRouter=DEBUG` 可按任务号查看审查路径、候选数和耗时，日志不包含问题、片段或令牌。

## 本机实测

2026-12-19 在隔离的 PostgreSQL、Redis、对象存储和 Java Keel `a053591` 上，对接实际的 `BAAI/bge-m3`、原生 `jev-1.16` 和经本机网关访问的 `workbuddy-ai/deepseek-v4.1-flash`。两端共用数据、上游模型和检索参数，分别使用独立 Agent。单并发，每题轮换请求先后顺序。耗时从提交 `AGENT` 到收到最终 SSE 或失败，包含会话创建、检索、判定、生成和回传。每端先预热一题，预热不计入统计。

### 历史 DM200 抽样

以下数据来自旧版首轮路由，只用于保留历史对照。当前实现不会用 JEV 跳过 ReAct 循环。

源数据来自已入库的 DM200 副本，47 份文档、32,254 个分块，启用关键词和向量索引。预热 Q1。固定选择 Q5、Q15 至 Q195，每隔 10 题取一题，共 8 道单证据、9 道多证据和 3 道无答案题。基线为 `603df9a`，两端都启用原有 Jev 重排和 `assess`。新版含首轮路由、作答提示及引用格式调整。后续补充了管理端开关、调试日志和仅在有历史时生效的续问提醒。这些单轮测量采用相同的默认选路参数。

[逐题指标](07-jev-agent-dm20.csv)按实际请求保留失败项。`gold_in_sources` 统计返回片段中能定位的标准证据，`gold_cited` 进一步要求回答明确引用相应编号。沿用 [DM200 的同文件唯一连续文本匹配](../../evaluation/measure_dm200.py)，标准窗口是归一化后的 32 个字符。只对 17 道有答案的题统计完整覆盖，失败计作零。该指标无法判断推理、数值和拒答是否正确。

| 同一轮对照 | 原版 | 新版 |
| --- | ---: | ---: |
| 20 题中位耗时，含失败 | 15.10 s | 13.68 s |
| 20 题 P95，含失败 | 20.12 s | 26.59 s |
| 两组都完成的 7 题中位耗时 | 13.34 s | 7.59 s |
| 两组都引全标准证据的 5 题中位耗时 | 13.34 s | 4.57 s |
| 收到成功结束事件 | 8/20 | 15/20 |
| 返回片段覆盖全部标准证据 | 6/17 | 13/17 |
| 直接引用覆盖全部标准证据 | 5/17 | 12/17 |
| 发起生成调用数，含失败 | 71 | 52 |
| `search` 工具执行次数，不含初查 | 60 | 42 |
| 已记录的生成模型输入 token | 355,529 | 230,987 |

- **提速集中在证据齐全的问题。** 14/20 题新版更快。8 道单证据题中位耗时从 13.82 s 降至 5.78 s。7 道记录为 `ANSWER_CANDIDATE` 的题都引全了标准证据，其中 6 道只调用一次生成模型。Q65 额外精读一次。该分组按新版决策事后选出，不能外推到所有请求。
- **初查有成本。** 成功任务中，初查加选路的中位耗时为 756 ms。20 题的生成调用总耗时从 191.95 s 降到 155.03 s。首次模型调用前的准备时间与工具耗时合计从 105.58 s 增至 108.89 s。这里包含会话内准备、检索、判定和其他工具。减少规划和重复生成是这轮的主要收益，无法据此判定数据库查询变快。
- **多跳仍有风险。** 9 道多证据题中位耗时为 14.56 s 和 14.60 s。新版的 Q25、Q55、Q115 在第 4 次生成记录 `MODEL_FAILED`，Q45、Q75 在第 4 次生成结束后仍未完成请求。Q85 找到了标准材料，答案没有引用它。Q175 引全 3 份证据却耗时 26.59 s。没有用重试覆盖这些结果。
- **小样本波动大。** 早期版本的另一轮配对中，原版完成 18/20，新路径完成 19/20，两端都引全 12/17，含失败的中位耗时为 15.16 s 和 9.34 s。随后发现部分证据可能诱发提前收尾，增加了完整检索前的引用限制并调整提示。两轮版本和服务状态有差异，不能合并计算。这里没有跑完整 200 题或独立答案裁判。

CSV 中 `model_calls` 按发起次数计，`model_failures` 为生成失败事件数。`model_start_ms` 为 Run 开始至首个生成请求的耗时，`model_ms` 和 `tool_ms` 是各步骤耗时之和，`model_input` 只统计已返回的用量。`route` 为空表示原版没有首轮路由或失败任务缺少完成节点。

### 同一构建只切换首轮路由

[12 条自建材料与逐题结果](07-jev-agent-simple.csv)包含 9 道单点事实和 3 道跨文档数值比较题。每条材料独立成文档，放在同一个测试知识库。预热第 3 题。两端使用同一构建、同一提示和同一服务配置，仅切换 `rag.jev.agent-routing-enabled`。本组覆盖可以直接从材料回答的短问题，不能用来预测多跳请求的分布。

| 12 题 | 关闭 | 开启 |
| --- | ---: | ---: |
| 端到端中位耗时 | 4.18 s | 2.50 s |
| 总生成调用 | 24 | 12 |
| 生成模型输入 token | 26,313 | 10,100 |
| 引全标准材料 | 12/12 | 12/12 |
| 关键数值正确 | 11/12 | 11/12 |

11 题加快，1 题变慢。中位耗时下降 40.1%，输入 token 下降 61.6%。两端都将 `9443 − 8443` 错算成 100，正确差值是 1000。即使提示中要求列出算式，生成模型仍会算错。Jev 的证据判断和最终引用门槛无法校验算术。

另测只有一半资料的问题时，新版进入 `RESEARCH` 并执行两次搜索，正确给出有依据的 35 天，同时指出缺少上传速度资料。该请求从 4.56 s 增至 6.14 s。无答案题两端均说明材料不足。

在续问“如果它提高 10 毫秒，目标变为多少？”时，两端曾直接沿用历史，被本轮引用校验拦下。现在 `BuildContext` 发现已有对话但没有本轮材料时，会在首步提醒先明确指代并查证。复测两端都检索了白鹭服务的 200 ms 目标，正确引用并回答 210 ms。开启路由后走 `RESEARCH`，多精读一次，用时 6.67 s，关闭时为 5.12 s。提醒无法保证每次都触发工具，最终仍由引用校验拦截无依据的回答。以上额外题不参与上表计算。

### 如何复测

使用两台本地 DocuMind 测试实例。共享同一份 [DM200 数据](../../evaluation/README.md)和登录凭证，向同一 Keel 实例登记两个独立的测试 Agent，回调端口分别指向两个待测实例。保持向量、生成、Jev、分块和重排参数相同。使用空白测试账号和独立的测试知识库，避免真实会话和记忆影响结果。每个回调地址只指向对应版本，避免请求跨到另一组。

- 对比完整改动时，基线运行 `603df9a`，候选运行 `18ba244`。两个实例都要显式加载相同的原生 Jev 配置。旧版可用 `spring.config.additional-location` 指定配置文件。
- 仅测路由开关时，两端使用同一构建。分别设置 `--rag.jev.agent-routing-enabled=false` 和 `--rag.jev.agent-routing-enabled=true`。确认管理端没有更高优先级的覆盖项。先查看候选端成功请求的 `AGENT.extraData.jev`，确认已启用原生协议。

在仓库根目录运行[配对脚本](../../evaluation/compare_agent.py)。以下端口按基线、候选排序，请换成实际端口。脚本提示输入测试账号的登录令牌，也可从 `DOCUMIND_TOKEN` 读取。若数据位于其他工作区，追加 `--data-dir /path/to/evaluation/data/dm200`。

```sh
python3 evaluation/compare_agent.py --ports 9090 9091 --kb-id "$DM200_KB_ID" > agent-dm20.csv
```

脚本仅连接本机端口。它会新建 42 个测试会话并触发真实模型调用，可能产生费用。标准输出只包含题号、分组、耗时、完成状态和证据数量。标准错误输出汇总结果。该脚本无需访问 Keel 数据库。如需核对生成次数，在 Keel 的对应 Run 里统计 `MODEL_STARTED` 事件，包含已发起但失败的调用。模型输入 token 仅来自实际返回用量的步骤。
