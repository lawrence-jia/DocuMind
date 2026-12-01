# 在 eval/baseline 上回放搜索并修复索引

Flyway V14 增加修复记录、原文来源、当前版本视图和 Wiki 失效触发器。正常问答默认保持 baseline 设置。启用某类已发布修复时，在 rag.chat.feedback-kinds 中填写 question、interval、wiki 的子集；示例配置也可通过 DOCUMIND_FEEDBACK_KINDS 指定逗号分隔的列表。打开 rag.chat.retrieval-diagnostics-enabled 后，管理端检索 trace 的 extra 包含各阶段排名、来源位置，prompt 节点包含实际送模引句。只在需要诊断时开启以限制 trace 体积。

## 用标注数据生成草稿

脚本使用 Python 标准库和管理员会话，所有读写按 KB 限定。每行是一个 JSON 对象。下面的 ID、版本、码点偏移要替换成当前语料的真实值。evidenceGroups 支持多组等价答案，组内来源必须全部命中。fromCp 是相对于对应原始 chunk 的起始码点，quote 是连续原文。只把已审阅、能从知识库公开原文验证的问法放入 repair.searchText。

```json
{"id":"guide-17","split":"adapt","kb":"KB_ID","question":"断网几天会丢数据？","rescueQuery":"缓存保留时长","topK":5,"evidenceGroups":[[{"docId":"DOC_ID","chunkId":"CHUNK_ID","version":1,"fromCp":0,"quote":"离线缓存保留 72 小时。"}]],"repair":{"kind":"question","searchText":"断网几天会丢数据？"}}
```

在环境变量 DOCUMIND_TOKEN 中提供管理员 Authorization 值。以下命令假设 API 在本机 8080 端口。

```sh
python3 scripts/replay-search-feedback.py adapt.jsonl --api http://localhost:8080/api/documind --propose
python3 scripts/replay-search-feedback.py heldout.jsonl --api http://localhost:8080/api/documind --kinds question --draft PATCH_ID
```

脚本先跑 baseline，逐题区分候选、重排、上下文选择、提示词裁剪。只有开发样本确实漏召回，且补查在实际送模片段中找齐一组原文时才创建草稿。重复请求按知识库、修复内容、位置、版本和原文标识幂等。逐题 JSON 输出到 stdout，汇总输出到 stderr。用 `--candidate-budget` 设置相同的融合候选上限。`--compare-rescue` 另报指定补查词的单独结果，便于观察持久改进能否找回原本依赖补查的证据。固定相同 KB 快照、模型、topK、提示词预算与 rewrite 后 queries；留出题单独保存。这里衡量检索和实际上下文，答案生成正确率需另测。

## 管理端接口

路径前缀是 `/api/documind/rag/retrieval-feedback/{kb}`。所有操作要求 admin。

| 请求 | 用途 |
|---|---|
| POST /replay | 传 question、可选 queries、topK、kinds、draft。显式空 kinds 是基线；draft 只允许预览指定草稿。返回各阶段排序、来源版本位置和预算裁剪后的引用正文。 |
| POST /proposals | 传 kind、sampleRef、searchText、sources，Wiki 还需要 topic 和 sectionTitle。sources 每条含 chunkId、version、fromCp、quote。支持从人工复核样本直接生成草稿。 |
| POST /proposals/{id}/embedding | 仅用于开启向量检索的 KB 的 interval 草稿。模型调用在事务外执行，写入时复核当前模型和来源，按新增向量计入配额。 |
| PUT /proposals/{id}?active=true | 发布；Wiki 同事务生成分节内容、当前来源与修订快照。同主题同标题的新小节替换旧小节。 |
| PUT /proposals/{id}?active=false | 停用；Wiki 同步重建剩余小节。 |

局部区间需要同一文档已发布版本中至少两个有精确 offset 的连续文本块，按原分块序号递增给出。系统补齐中间可用的原文，验证重叠后只保留一份。有偏移间隔时用段落分隔符显示两处摘录。Wiki 小节要求同一知识库至少两份文档。命中小节会带回各文档的真实原句，每份文档独立参与后续排序。任何必要来源失效时，读路径丢弃该修复。源文档更新会将相关 Wiki 页置为 dirty；从有效来源生成并发布新小节或重新发布有效小节，可刷新页面修订。已发出的聊天引用保留当时的快照。

普通聊天只使用配置允许的 active 修复。事务性版本/原文校验覆盖人工改块、禁用和重解析。局部区间以独立候选参加融合，向量可复用该请求已计算的查询向量。问法和 Wiki 在相同通道里向同一原块至多投一票。当前实现采用人工核对或历史标注的反馈进行离线适配，不用单个赞踩自动修改共享索引。

## 用 ERM 自动更新问法索引

自动适配用未经标注的历史知识库问题。每批由管理员或任务调度程序启动，系统自行扩展、验证和发布。学习入口按单个知识库执行，选择可用于共享索引的历史问句。

1. 原问题先用已有索引检索。LLM 检查实际送模的原文，如果缺少必要条件，生成最多两个分别指向一个缺口的补查词。
2. 每个扩展项单独回放。LLM 对比前后证据，选择一处新增的、能独立回答原问题的原文，并给出可复用的通用问法。后台在被引用的原始文本块中定位逐字引文并检查版本。
3. 用相同的原问题预览新草稿。确认新增引文进入最终上下文，并让 LLM 判断整组证据是否足以回答。对同一知识库的 1 至 3 条独立回归问题对比新旧上下文。确认无退化后自动发布。
4. 每个原文块及版本最多自动发布三条问法。继续适配时使用此前发布的问法。评估失败的草稿可由管理员查看，停用和版本失效沿用原来的机制。

该实现借鉴 ERM 的正确性验证、逐项归因和有界累积。归因靠逐项补查、原文命中和草稿回放。索引用独立的词法入口累积问法，可逐条撤回。论文使用的 softmax 累计增益和键向量更新没有纳入本实现。[ERM §4](https://arxiv.org/html/2602.05152v1)

适配文件每行含 `id`、`split: "adapt"`、`kb`、`question`。回归文件每行含 `split: "regression"`、`kb`、`question`。每个知识库的回归文件至少有一条与触发样本不同的稳定问句。最终留出评测题另存。

```sh
python3 scripts/replay-search-feedback.py adapt.jsonl \
  --api http://localhost:8080/api/documind --learn --regressions regression.jsonl
```

脚本逐条调用管理员接口 `POST /rag/retrieval-feedback/{kb}/learn`，stdout 输出每条样本的发布结果、草稿 ID、`regressionQueries` 与 `latencyMs`，stderr 输出按五类 `status`（`published`、`no_expansion`、`no_verified_gain`、`replay_rejected`、`capacity_or_existing`）统计的漏斗汇总及 `learnP50Ms`/`learnP95Ms`。配合 `--eval-dataset heldout.jsonl --checkpoints 0 50 100 150` 可在串行适配过程中直接输出各检查点的留出集曲线，无需数据库快照回滚。

回放评测还支持以下参数与诊断字段：
- `--top-k` 覆盖单条样本的 `topK`（如计算 `nDCG@10` 时传 `10`），`--doc-map` 传入 `docId` 到外部语料 ID 的 JSON 映射。
- 若样本包含 `qrels`（相关性标注字典），脚本自动按阶段计分（同文档按首次出现去重）：`Recall@30` 取自 `stages.fused`，`nDCG@10` 取自 `stages.collapsed`（为空时退回 `selected`），`Hit@5` 取自真实送模引句 `sent`。
- 每次实验回放都会记录 `feedbackFired`（`{kb}/feedback` 通道是否有候选）与 `feedbackHit`（该通道是否命中证据），并按样本可选字段 `touched`（`byTouched`）与 `tag`（`byTag`）拆分统计；同时输出基线与实验组的 `P50`/`P95` 延迟。

线上问答通过 `rag.chat.feedback-kinds` 开启 `question` 使用已发布结果。效果对照可直接跑同一个留出评测文件，比较基线、临时补查以及已发布问法的首轮召回。
