# DocuMind 综合测评集 DM200

**固定 200 道题，共用一个包含 24,265 条原始语料的知识库。** 同一问题在不同版本上面对相同的干扰文档。目标是验证混合检索、证据选择和动态补查的收益，并定位退化发生在哪个阶段。

DM200 使用 `BAAI/bge-m3` 生成 1,024 维向量，证据判定使用 `Kev-4b`，常规重排使用 `BAAI/bge-reranker-v2-m3`。索引完整性核对和检索质量测评分别进行。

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

在仓库根目录使用 Python 3.9+ 标准库构建。默认从同级目录 `../方案评估/检索评估/datasets/` 读取已整理的本地快照，需要原始归档。命令拒绝覆盖已有产物。第二条命令用于在空目录中复核。

```bash
python3 evaluation/build.py
python3 evaluation/build.py --source ../方案评估/检索评估/datasets --out evaluation/data/check
```

| 本地文件 | 用法 |
| --- | --- |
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

## 首轮实验

1. 单独建立一个 DM200 知识库，仅导入 `upload/` 中的原文。待发布后核查所有文件、全局段落编号及证据正文映射。所有问题使用同一个知识库，不按题源或题型路由。向模型只提交问题，答案、证据编号和题型仅供离线判分。
2. 按[统一检索流程](../docs/02-architecture/04-rag-pipeline.md)做配对实验。A 关闭、B 开启 `rag.chat.follow-up-enabled`。两组启用 JEV，固定 Git 提交、语料版本、模型、重排、上下文预算、反馈快照和低并发条件。禁用评测反馈写入。开发时可用 `/rag/retrieval-feedback/{kb}/replay` 只传 `question` 排查，显式传 `queries` 会跳过补查。
3. 正式测评时每题新建独立会话，调用 `/rag/v3/chat`。开启 `rag.chat.retrieval-diagnostics-enabled`，用 `taskId` 关联同次请求的阶段、最终正文和回答。按原文位置与裁剪后 `sources[].snippet` 对照段落，忽略仅命中标题的片段。追踪召回、融合、重排、选择、补查和上下文裁剪各阶段的丢失位置。
4. 计算每题标准证据覆盖比例再取均值，同时报告全部标注证据命中率。分别判断答案是否正确、关键结论是否有正文支持，两项都通过计入有据正确率。替代证据、判分分歧和退化题需人工检查。
5. 按题号对齐两个版本，报告补查触发数、由缺到全、由全到缺、净变化，以及 P95 首字延迟、P95 完成耗时、模型调用量。对比共同有效样本，同时公布总分母、缺失数和请求成功率。少量变化先复跑确认。[并发与故障测试](../docs/优化.md)单独执行。
