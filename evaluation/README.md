# DocuMind 综合测评集 DM200

**固定 200 道题，共用一个包含 24,265 条原始语料的知识库。** 同一问题在不同版本上面对相同的干扰文档。目标是验证混合检索、证据选择和动态补查的收益，并定位退化发生在哪个阶段。

V8 的向量和普通重排模型分别是 `BAAI/bge-m3` 与 `BAAI/bge-reranker-v2-m3`。智能推理在首轮取证、继续检索和回答校验时按需调用 JEV（`reasoning_effort=none`），主问答由 Keel 通过本机 WorkBuddyAI 调用 `workbuddy-ai/deepseek-v4.1-flash`。

## 四组正式全量测评对照

当前测评机仅保留 DocuMind 两种模式与 WeKnora 两种模式共四份正式全量基线。检索和有据正确率使用 180 道有标准证据的题，20 道无答案题另计。

| 系统与模式 | 结果目录 | Recall@5 | 前五完整命中 | 全部证据覆盖 | 有据正确 | 企业题有据正确 | 无答案断言 | 平均 / P95 耗时 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **DocuMind 智能推理（V8 封盘版，c=4）** | `v8_aligned_medium_c4` | 80.60% | 67.78% | **94.40%** | **158/180** | **77/80** | **0/20** | **19.23s / 49.95s** |
| WeKnora 智能推理 | `weknora_smart_reasoning` | 81.34% | 67.22% | 94.21% | 157/180 | **77/80** | 7/20 | 30.88s / 108.41s |
| DocuMind 快速问答（Jev 1.16） | `run_004_jev116` | **85.74%** | **72.78%** | 90.23% | 153/180 | 74/80 | 5/20 | 14.64s / 40.72s |
| WeKnora 快速问答 | `weknora_quick_answer` | 71.81% | 61.11% | 73.06% | 106/180 | 44/80 | 0/20 | 6.93s / 13.02s |

四组数据来自不同时间的归档。DocuMind 智能推理和快速问答的并发分别为 4 和 2，WeKnora 快速问答为 3，智能推理归档未明确并发数。耗时用于了解各次运行的表现，不能据此推算同并发下的加速比例。

## V8 智能推理测评（最终封盘版）

封盘提交为 `25e6757`。本次独立运行全部 200 题，未合并其他版本的回答或判分。Keel 主问答使用 `reasoning_effort=medium`、`temperature=0.7` 和 16,384 个输出 token 上限，JEV 单独使用 `reasoning_effort=none`。

- **有据正确**为 158/180（87.78%），单证据题 78/80，多证据题 80/100。按题源分别为企业题 77/80、中文新闻 53/60、MuSiQue 20/30、MultiHop 8/10。
- **证据充分**为 165/180（91.67%），160 题找全标准证据。各题证据覆盖比例的均值为 94.40%，MRR@5 为 86.30%。20 道无答案题中 19 道拒答、1 道明确披露局限。
- **请求与判分**共 204 次问答尝试。Q1、Q11 超时，Q199、Q200 租约失效，四题补跑成功。200 题均完成自动盲评，`INTAKE INVALID` 为 0。两条同系列裁判通道分别完成 134 题和 66 题，逐题模型名与请求哈希保留在 `grades.jsonl`。
- **耗时**取每题成功请求的服务端时长。平均 19.23 秒，P50 为 14.47 秒，P95 为 49.95 秒，最长 81.25 秒。将 200 个时长升序排列，封盘值对应中间两项均值和第 191 项。[通用报告脚本](report_dm200.py)按向上取整的排名取第 100 和 190 项，同一数据会显示 14.32 秒和 49.26 秒。比较时请注明取值方法。

### 本机查阅

`data/` 和 `results/` 由 Git 忽略。四个归档目录均位于 `evaluation/results/dm200/`，内含 `report.md`、`summary.json` 与 `config.json`。`RECOVERY_NOTE.md` 说明留存范围。仅 V8 目录另含完整的逐题回答、链路、冻结输入、检索指标和判分。其余三组只保留汇总资料，不能重建原始逐题对照。早期小样本记录见[历史评测](../docs/历史评测/README.md)。

## 限额小样本

V8 的评测入口会核对数据库中 DM200 库的 `fallback_policy`。只有 `STRICT_ABSTAIN` 才能启动，避免将通用回答计入有据正确率。详见[回答依据与兜底策略](../docs/02-architecture/11-evidence-policy.md)。

日常调优先运行 `python3 -B -m unittest discover -s evaluation`。这个命令不调用模型。需要真实抽测时用 [probe_agent.py](probe_agent.py)，必须明确给出题号和独立的结果目录。例如下面的命令会消耗 **4 道问答及其判分** 的额度。每道智能推理可能包含多次生成和 JEV 调用。

```bash
python3 evaluation/probe_agent.py --out evaluation/results/dm200/my_probe --qids 14 77 142 176
```

每批 1–4 题并发，同一目录累计最多 8 题。调用前写入 `reservations.jsonl`，失败或中断也保留名额。每题单独会话，只发起一次问答，成功后最多判一次。判分晚于当批全部问答，与历史 V7 一样只向裁判呈现实际返回的证据。请保留失败记录，不将缺失评分计作通过。原始问答、追踪、证据命中和判分分别保存在 `predictions.jsonl`、`traces.jsonl`、`retrieval.jsonl`、`grades.jsonl`。不要用按退化题选出的小样本估算全量准确率。

## 新建 V8 全量测评

仅在计划全量测评时运行。问答和判分都会消耗模型额度。先确认 DM200 已完成入库、知识库为严格策略、Keel 参数与目标配置一致。每轮使用新目录，保留失败尝试。

```sh
out=evaluation/results/dm200/new_v8_run
python3 evaluation/run_dm200.py --out "$out" --mode AGENT --concurrency 4 --request-timeout 330
python3 evaluation/report_agent_run.py freeze --out "$out" --server-timings
python3 evaluation/judge_dm200.py --out "$out/judged" --workers 2
python3 evaluation/report_agent_run.py report --out "$out"
```

`freeze` 和 `report` 只读取本地材料。新运行的冻结输入放在 `judged/`，封盘归档保留当时的平铺目录和双通道判分格式。不要对封盘目录执行上述命令。

## Keel 智能推理全量测评

[agent_dm200.py](agent_dm200.py) 通过 DocuMind 的 `AGENT` 接口实测。同一份 DM200 必须已完整入库，模型、索引和分块配置需保持固定。请用独立测试账号及测试知识库，确保测试模型和本机裁判可用。每题新建会话，单并发，首题计入统计。以下是早期单并发工具的命令，V8 的四并发流程见上节。请为每次新实验指定新目录，脚本会提示输入令牌，也可以通过 `DOCUMIND_TOKEN` 提供。

```sh
out=evaluation/results/dm200/agent_001
python3 evaluation/agent_dm200.py run --port 9090 --kb-id "$DM200_KB_ID" --out "$out"
python3 evaluation/judge_dm200.py --out "$out" --workers 2
python3 evaluation/agent_dm200.py report --out "$out"
```

- 题库在其他工作区时，第一条 Python 命令追加 `--data-dir /path/to/evaluation/data/dm200`。中途退出后可原样续跑。已记录的失败请求默认不重发。只补缺失成功回答时显式加 `--retry-failed`，保留原始尝试和失败题号。已有相同格式的逐题观测文件时可用 `freeze` 代替 `run`，不再请求 Agent。
- 收齐 200 份唯一成功回答后才可冻结和判分。按原始顺序匹配返回的正文片段，另按回答中的显式编号计算引全标准段落数。沿用原有[正文匹配](measure_dm200.py)和[盲评规则](judge_dm200.py)，判分只看到问题、参考答案、回答及返回的正文。裁判格式错误时只给判分命令加 `--retry-failed`。
- `summary.json` 给出完整耗时、首字、分组质量和无答案题行为。`review.html` 支持逐题核对，`results.csv` 保留判分理由。目录中的回答、证据和判分材料仅保存在本地。详细实测见[首版故障复盘](../docs/历史评测/agent-dm200.md)和[共享检索后的 DM200 对照](../docs/历史评测/agent-shared.md)。

## 一套题，三个分母

| 题源 | 题数 | 单证据 | 多证据 | 无答案 | 原始语料 | 主要场景 |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| [EnterpriseRAG-Bench](https://github.com/onyx-dot-app/EnterpriseRAG-Bench) | 80 | 60 | 20 | 0 | 10,000 | 企业制度、工单、邮件、跨文档和冲突信息 |
| [CRUD-RAG](https://github.com/IAAR-Shanghai/CRUD_RAG) | 60 | 20 | 40 | 0 | 2,000 | 中文单篇与跨篇问答 |
| MuSiQue | 30 | 0 | 30 | 0 | 11,656 | 2、3、4 跳推理各 10 题 |
| [MultiHop-RAG](https://github.com/yixuantt/MultiHop-RAG) | 30 | 0 | 10 | 20 | 609 | 时间、比较、推断与证据不足 |
| **合计** | **200** | **80** | **100** | **20** | **24,265** | **357 条问题与证据关联** |

1. **180 道可回答题**计算检索和回答质量，单证据 80 题、多证据 100 题分别报告。多证据题按不同标准段落数划分，不等同于推理跳数。
2. **20 道无答案题**统计无依据断言数和比例，每错 1 题相差 5 个百分点。单独复核系统是否承认资料不足，以及是否把模型补充误称为库内事实。
3. **全部 200 题**记录请求成功、耗时和失败原因。请求失败、超时、映射缺失、判分缺失均列出题号。不得将它们当作正确拒答。

按用途控制规模。[Databricks](https://docs.databricks.com/aws/en/agents/tutorials/ai-cookbook/evaluate-define-quality)建议评估集优先做到 100–200 题，[Dropbox Dash](https://dropbox.tech/machine-learning/practical-blueprint-evaluating-conversational-ai-at-scale-dash)每次 PR 检查约 150 道固定查询。DM200 用于固定版本回归。公开题已参与过历史实验，中文题主要来自新闻，企业材料来自模拟公司，无答案题只覆盖英文。分组结果不能直接推算线上准确率或中文企业用户满意度。

## 数据和复现

在仓库根目录使用 Python 3.9+ 标准库构建。默认从 `evaluation/data/sources/` 读取冻结的四个题源。该目录仅在本机保存，和生成的 `data/dm200/` 一起备份。新检出仓库需要恢复源文件或用 `--source` 指定同结构的快照。以下两条命令任选一条，已有成品时用第二条核对，构建器拒绝覆盖已有输出。不同 SQLite 版本生成的数据库文件哈希可能不同，本机用 `/usr/bin/python3` 可逐字节重建原始文件。

```bash
python3 evaluation/build.py
python3 evaluation/build.py --out evaluation/data/check
```

| 本地文件 | 用法 |
| --- | --- |
| `evaluation/data/sources/` | 企业库 10K 原文与标注、四组候选题、其余三库正文、MultiHop-RAG 原始问题与来源清单 |
| `evaluation/data/dm200/questions.csv` | 人工审题，含题目、参考答案、来源与证据编号 |
| `evaluation/data/dm200/dm200.sqlite` | 离线标注库，包含问题表 `questions`、语料表 `passages` 和关联表 `qrels` |
| `evaluation/data/dm200/dataset.jsonl` | 每行一题，保留原题号、答案、全局证据编号 `pids` 与对应正文 |
| `evaluation/data/dm200/upload/` | 仅此目录用于导入知识库。47 个 Markdown 文件，按段落边界分包 |
| `evaluation/data/dm200/manifest.json` | 题量、关联数及题单和语料的 SHA-256，与 [锁定清单](dm200.lock.json) 一致 |

本地 SQLite 仅存放语料与标注，DocuMind 使用 PostgreSQL 和 pgvector。题单、参考答案和证据映射不进入知识库。

### 正式入库与验收

从仓库根目录运行。需要已启动的本地后端、DocReader 和 `documind-bench-postgres`。模型密钥只由后端从私有部署配置读取。脚本使用 `deploy/.env` 的管理员密码登录本机。

```bash
python3 evaluation/prepare_dm200.py
python3 evaluation/verify_dm200.py
```

- 上传前验证 47 个源文件与冻结清单。目标知识库名为 DM200，集合名为 `dm200_bge_m3`，同时打开向量检索与关键词检索。按标题切分，目标长度为 4,096 字符，重叠为 0。保留完整结构时单块可能更长。关闭自动摘要、标签和问题生成。
- 脚本通过上传接口提交文件，同一时间最多处理四份文档。DocuMind 负责解析、分块、向量化和发布，按单实例的请求和 token 预算调整发送速度。重启时复用同名同哈希的已上传文件。有失败文档时先排查分块日志，处理后再续传。不要修改原始语料或向数据库手工补向量。
- 验收脚本只读本地数据。从 SQLite 按段落编号还原上传文件并核对哈希，再与按序拼接的已发布正文比对，忽略空白及解析时清理的 NUL、BOM。另检查题目与证据的数量和外键、向量维度、模型签名和输入哈希。验收通过后再进行检索质量测评。

### 选题与证据校验

- [构建器](build.py)从 `benchmark_1000` 读取各题源，企业题结合 `EnterpriseRAG-Bench/dataset_470_10k` 的完整万条语料及题型元数据。每层按 `SHA-256("42|题源键|原题号")` 升序取样，题源键见脚本。最终题号按问题正文哈希排序。
- 企业题选单证据和 2–6 条不同证据两组，避开重复标注及过长证据清单。中文题按 1、2、3 条证据各取 20 题。新闻可回答题含时间和比较各 4 题，正反答案各半，另有推断 2 题。
- 无答案题取自本地原始 MultiHop-RAG 的 `null_query`。固定 20 个题号，检查原始无证据标注，并在合库后检查关键实体全名缺失。此检查无法排除别名、翻译或其他等价证据，首次正式判分前需逐题复核。MultiHop-RAG 的 `source_qid` 为原始 JSON 数组从 1 开始的行号，其余为各自题集中的题号。
- 原始段落按题源分配全局唯一编号，保留原始编号和分包文件名。构建时比对标注正文、题源编号、数据库外键及冻结的内容摘要。更新语料或题单时另起版本，旧分数保留原版本号。

在 SQLite 中可直接展开一道题的证据，替换末行题号即可。

```sql
SELECT q.question, q.answer, p.pid, p.part, p.body
FROM questions q
LEFT JOIN qrels r ON r.qid = q.qid
LEFT JOIN passages p ON p.pid = r.pid
WHERE q.qid = 3;
```

### WeKnora 本机对照

`prepare_weknora_dm200.py` 和 `run_weknora_dm200.py` 需要 Python 的 `requests` 包和本机私有文件 `evaluation/weknora.local.json`，文件权限设为 `600`。JSON 根对象的 `weknora` 字段包含 `base_url`、`email`、`password`。只填写本机测试服务的地址和账号，默认地址是 `http://127.0.0.1:8080/api/v1`。文件已加入 Git 忽略规则。离线构建、查看结果和离线复算无需登录。

## 留存问答与判分

运行 `python3 evaluation/run_dm200.py --help` 可查看在线跑测参数。新实验用 `--out` 指定独立目录，每次运行保留 `config.json`、`predictions.jsonl`、`traces.jsonl` 和失败记录。正式跑测会新建会话并调用模型。判分可以独立使用已经生成的回答。

### 主指标和诊断项

| 分母 | 指标 | 判定 |
|---|---|---|
| 可回答 180 题 | **有据正确率** | 回答完整正确，所有关键事实和必要推理均有该系统提供的正文支持 |
| 同上 | 完整正确率、充分有据率 | 两者独立判定。仅部分正确或仅部分支持不计入对应分子，拒答记 0 |
| 同上 | Recall@5、MRR@5、完整命中@5、证据覆盖 | 按标准段落正文匹配，同题等权。另列命中的标注关联总数 |
| 无答案 20 题 | 拒答、披露补充、直接回答 | 三者互斥。另列未披露且依据不足的直接回答，单独检查错引与标注疑点 |
| 全 200 题 | 原始成功请求数 / 总尝试、最终覆盖、首字及完整耗时 P50/P95 | 用成功请求的客户端时间和最近秩分位数。不同并发下只对照记录 |
| DocuMind 实际补查题 | 补查前后覆盖、补齐和退化题号 | 从实际检索轮次读出最后一次原问题选择和最终选择，按分块与正文位置重叠至少 32 个 Java 字符单元计。仅用于同次请求诊断 |

证据匹配先消除段落标题和空白，做 NFKC 规范化及大小写折叠。分块与题目标注的同文件正文必须共享一段连续、在文件中唯一的 32 字符文本。短于 32 字符时要求整段匹配。命中反映看到了段落的一部分，关键答案是否得到支持由裁判另判。顺序分别为 DocuMind 最终提示词引用、快速问答的返回引用、智能推理工具结果首次出现的顺序。智能模式按分块 ID 去重，只有 ID 时通过原库查回正文，校验知识库、文件名及更新时间。报告另列排除还原正文后的覆盖率。不同分块长度和工具上下文预算会影响指标。

### 三组原始回答的联合评测

仅适用于另行保留了三组完整原始输入的实验。每组必须包含 `config.json`、`predictions.jsonl` 和 `traces.jsonl`，每题恰好有一条成功回答。当前四份归档缺少 WeKnora 的逐题输入，不能直接运行此流程。

[prepare_judge.py](prepare_judge.py) 中的 `RUNS` 默认使用 `run_001`、`weknora_quick_answer` 和 `weknora_smart_reasoning`。若有其他实验目录，请将三组输入指向对应的独立副本。首次还原 WeKnora 智能推理证据还需要原始 PostgreSQL。已有冻结输入可跳过准备，已有完整判分时只需运行最后一行。判分会调用模型。

```bash
python3 evaluation/prepare_judge.py
python3 evaluation/measure_dm200.py
python3 evaluation/judge_dm200.py --workers 4
python3 evaluation/report_dm200.py
```

只有判分命令会向本机 WorkBuddy 网关 `127.0.0.1:3425` 发送模型请求，使用 `workbuddy-ai/deepseek-v4.1-flash`。每次仅发送一题、一份回答、参考答案和该系统的编号证据，不传组名、任务 ID、历史成绩或其他系统答案。保留回答原文，措辞和引用格式仍可能透露系统来源。参考答案只用于判断正确性，不能充当证据。请求按固定种子打乱，判分结果逐条落盘。裁判与生成系统使用同一模型系列，可能存在自评偏差，尤其需要复核边界样本。

首次输出上限 2,048 token。格式或服务错误单条最多尝试 3 次。仍有缺项时判分命令以非零状态退出，先检查 `judged/errors.jsonl`，再运行 `python3 evaluation/judge_dm200.py --retry-failed --workers 3`。补判只处理未成功的记录，提醒合法证据编号并将上限提高到 8,192 token。中断后可重复执行常规判分命令，已成功项自动跳过。汇总要求全部 600 个结果无重复，按请求哈希核验题目、证据、模型与规则。

- `judged/manifest.json` 和 `cases.jsonl` 固定输入、哈希与证据还原记录。原始分块或语料变化时应换目录重新准备。
- `judged/retrieval.jsonl` 保存逐题检索命中和补查前后的证据。 `rubric.json`、`grades.jsonl` 和 `errors.jsonl` 保存裁判规则、逐题判定和未通过的尝试。
- `judged/report.md` 和 `summary.json` 汇总分组结果及配对差值。`review.html` 提供按题目、分组和引用告警筛选的本地对照页。`answers.csv` 含所有回答。 `review.csv` 列出无答案题、正确性与支持度不一致、错引告警及支持证据涉及还原正文的题。
- 双方按同一题号比较有据正确率。按单证据和多证据分层重采样 10,000 次，固定种子 42。区间反映本题集抽样差异，不能代替多次裁判复测或人工复核。
