# DocuMind 综合测评集 DM200

**固定 200 道题，共用一个包含 24,265 条原始语料的知识库。** 同一问题在不同版本上面对相同的干扰文档。目标是验证混合检索、证据选择和动态补查的收益，并定位退化发生在哪个阶段。

DM200 使用 `BAAI/bge-m3` 生成 1,024 维向量，`run_003` 的 JEV 和生成使用 `workbuddy-ai/deepseek-v4.1-flash`，常规重排使用 `BAAI/bge-reranker-v2-m3`。索引完整性核对和检索质量测评分别进行。

## 2026-12-18 封版结果

`run_003` 对应统一证据快照版本 `55c679f`，`run_002` 对应 `22201af`。四组各保留 200 道成功回答。以下使用同一 DeepSeek V4.1 Flash 裁判，在 180 道有标准证据的题上对比。企业题是其中的 80 道。

| 系统 | Recall@5 | 前五完整命中 | 全部证据覆盖 | 有据正确 | 企业题有据正确 |
| --- | ---: | ---: | ---: | ---: | ---: |
| DocuMind `run_003` | 84.95% | 73.33% | 89.12% | 148/180 | 73/80 |
| DocuMind `run_002` | 85.19% | 73.33% | 90.37% | 152/180 | 71/80 |
| WeKnora 智能推理 | 81.34% | 67.22% | 94.21% | 157/180 | 77/80 |
| WeKnora 快速问答 | 71.81% | 61.11% | 73.06% | 106/180 | 44/80 |

新版 200 题的末轮证据指纹与最终提示词均一致。新版对智能推理有据正确率相差 −5.00 个百分点，配对重采样 95% 区间为 [−10.56, +0.56] 个百分点。两组可见证据口径和长度不同，结果只能描述这组问答。新版 Q88 首次超时，重试成功，可靠性按 200/201 记录。

### 在有本地数据的工作区查阅

`data/` 与 `results/` 由 Git 忽略。以下路径相对 `evaluation/results/dm200/`。查阅结果无需启动模型。

- `report.md` 是入库验收，`run_003/` 存放新版问答和链路。`judged_003/report.html` 或 `judged_003/report.md` 是四组对比，`judged_003/review.html` 可按题号查看回答、证据及两套评分。
- `judged_003/deepseek/answers.csv` 和 `judged_003/deepseek/summary.json` 是统一裁判的 800 条明细与汇总。旧三组中已有 122 条 DeepSeek 评分，另行复核原先由 MiniMax 判过的 478 条，再合并新版 200 条 DeepSeek 评分。原始判分保留在 `judged/` 和 `judged_003/`。
- `judged_003/audit.json` 记录逐题核验。统计按原始题号配对，每份回答在同一套统计里只出现一次。旧版 131/180、智能推理 144/180 是混用裁判的结果，跨组比较使用上表。

## Keel 智能推理全量测评

[agent_dm200.py](agent_dm200.py) 通过 DocuMind 的 `AGENT` 接口实测。同一份 DM200 必须已完整入库，模型、索引和分块配置需保持固定。请用独立测试账号及测试知识库，确保测试模型和本机裁判可用。每题新建会话，单并发，首题计入统计。首次运行在仓库根目录执行下面几条命令。请为每次新实验指定新目录，脚本会提示输入令牌，也可以通过 `DOCUMIND_TOKEN` 提供。

```sh
out=evaluation/results/dm200/agent_001
python3 evaluation/agent_dm200.py run --port 9090 --kb-id "$DM200_KB_ID" --out "$out"
python3 evaluation/judge_dm200.py --out "$out" --workers 2
python3 evaluation/agent_dm200.py report --out "$out"
```

- 题库在其他工作区时，第一条 Python 命令追加 `--data-dir /path/to/evaluation/data/dm200`。中途退出后可原样续跑。已记录的失败请求默认不重发。只补缺失成功回答时显式加 `--retry-failed`，保留原始尝试和失败题号。已有相同格式的逐题观测文件时可用 `freeze` 代替 `run`，不再请求 Agent。
- 收齐 200 份唯一成功回答后才可冻结和判分。按原始顺序匹配返回的正文片段，另按回答中的显式编号计算引全标准段落数。沿用原有[正文匹配](measure_dm200.py)和[盲评规则](judge_dm200.py)，判分只看到问题、参考答案、回答及返回的正文。裁判格式错误时只给判分命令加 `--retry-failed`。
- `summary.json` 给出完整耗时、首字、分组质量和无答案题行为。`review.html` 支持逐题核对，`results.csv` 保留判分理由。目录中的回答、证据和判分材料仅保存在本地。详细实测见[首版故障复盘](../docs/02-architecture/08-agent-dm200.md)和[共享检索后的 DM200 对照](../docs/02-architecture/09-agent-shared.md)。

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

`prepare_weknora_dm200.py` 和 `run_weknora_dm200.py` 需要 Python 的 `requests` 包和本机私有文件 `evaluation/weknora.local.json`，文件权限设为 `600`。JSON 根对象的 `weknora` 字段包含 `base_url`、`email`、`password`。只填写本机测试服务的地址和账号，默认地址是 `http://127.0.0.1:8080/api/v1`。文件已加入 Git 忽略规则。离线构建、查看历史结果和复算 MuSiQue 无需登录。

### 历史实验

`evaluation/results/history/5add26a/` 留存旧版三库的 400 题及旧指标实现。`python3 evaluation/results/dm200/musique30_agent_001/rescore.py` 离线复核 30 道同题结果。其余历史评测的有效输出归档于 `evaluation/results/history/experiments.zip`，与本次 DM200 分开统计。历史内容均保存在本机。

## 留存问答与判分

运行 `python3 evaluation/run_dm200.py --help` 可查看在线跑测参数。新实验用 `--out` 指定独立目录，保留旧版的 `config.json`、`predictions.jsonl`、`traces.jsonl` 和失败记录。正式跑测会新建会话并调用模型。判分可以独立使用已经生成的回答。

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

### 基础脚本的复现范围

仓库根目录的以下命令对应 `prepare_judge.py` 默认配置的三组输入，即 DocuMind `run_002` 和 WeKnora 的 `weknora_quick_answer`、`weknora_smart_reasoning`，输出到 `judged/`。每题每组必须恰好有一条成功回答。封版的四组对照额外使用 `run_003` 和本地 `judged_003/` 下的复核材料。需要重做实验时在独立副本中操作，避免覆盖冻结结果。

脚本使用 Python 3.9+ 标准库。首次准备需要 Docker 中原来的 WeKnora PostgreSQL。若已有冻结输入 `judged/cases.jsonl` 和清单，可以跳过第一步。检索计算读取原始记录与冻结题库，独立于模型判分。

```bash
python3 evaluation/prepare_judge.py
python3 evaluation/measure_dm200.py
python3 evaluation/judge_dm200.py --workers 4 --qids 1 4 6 39
python3 evaluation/judge_dm200.py --workers 8
python3 evaluation/judge_dm200.py --retry-failed --workers 3
python3 evaluation/report_dm200.py
```

本轮保留已经通过校验的 478 条 MiniMax M4 评分，剩下 122 条由 DeepSeek V4.1 Flash 补齐。原评分及规则保存在 `judged/minimax/`，汇总时逐条校验。切换时 12 条重复冒烟结果单独保存在 `duplicate_check.jsonl`，不参与评分。各组按实际裁判数量披露，另列三个回答均由同一裁判评价的题目子集。没有历史评分的新实验会使用 DeepSeek 全量判分。

只有判分命令会向本机 WorkBuddy 网关 `127.0.0.1:3425` 发送模型请求，使用 `workbuddy-ai/deepseek-v4.1-flash`。每次仅发送一题、一份回答、参考答案和该系统的编号证据，不传组名、任务 ID、历史成绩或其他系统答案。保留回答原文，措辞和引用格式仍可能透露系统来源。参考答案只用于判断正确性，不能充当证据。请求按固定种子打乱，判分结果逐条落盘。裁判与生成系统使用同一模型系列，可能存在自评偏差，尤其需要复核边界样本。

首次输出上限 2,048 token。格式或服务错误单条最多尝试 3 次。仍有缺项时判分命令以非零状态退出，先检查 `judged/errors.jsonl`，再执行上面的补判命令。补判只处理未成功的记录，提醒合法证据编号并将上限提高到 8,192 token。中断后可重复执行常规判分命令，已成功项自动跳过。汇总要求全部 600 个结果无重复，按请求哈希核验题目、证据、模型与规则。

- `judged/manifest.json` 和 `cases.jsonl` 固定输入、哈希与证据还原记录。原始分块或语料变化时应换目录重新准备。
- `judged/retrieval.jsonl` 保存逐题检索命中和补查前后的证据。 `rubric.json`、`grades.jsonl` 和 `errors.jsonl` 保存裁判规则、逐题判定和未通过的尝试。
- `judged/report.md` 和 `summary.json` 汇总分组结果及配对差值。`review.html` 提供按题目、分组和引用告警筛选的本地对照页。`answers.csv` 含所有回答。 `review.csv` 列出无答案题、正确性与支持度不一致、错引告警及支持证据涉及还原正文的题。
- 双方按同一题号比较有据正确率。按单证据和多证据分层重采样 10,000 次，固定种子 42。区间反映本题集抽样差异，不能代替多次裁判复测或人工复核。
