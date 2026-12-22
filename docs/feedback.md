# 用反馈索引修复漏召回

当用户反复用“断网几天会丢数据”提问，而文档只写“缓存保留时长”时，可以把经过复核的常用问法关联到已发布原文。先用[检索链路](retrieval.md)确认问题发生在召回阶段。若证据已经送到模型，先排查上下文和生成。

[管理接口](../backend/documind-L3-rag/src/main/java/com/documind/rag/controller/RetrievalFeedbackController.java)要求管理员角色，以下路径都相对 `/api/documind/rag/retrieval-feedback/{kb}`。线上默认 `rag.chat.feedback-kinds` 为空。发布后还需启用对应类型才能用于普通问答。

## 用留出题验证

在仓库根目录运行[回放脚本](../evaluation/replay_search_feedback.py)。设置环境变量 `DOCUMIND_TOKEN` 为管理员请求的 `Authorization` 值。回放可能调用模型，不写入对话。`--propose` 会写入草稿，`--learn` 会尝试直接发布。

1. 准备两个 JSONL 文件。`adapt.jsonl` 用于分析和生成修复，`heldout.jsonl` 单独留作验证。每行一个样本。下例中的 ID、版本、起始码点 `fromCp` 和连续原文 `quote` 要用实际分块的值替换。每个 `evidenceGroups` 内层数组是一套完整证据，命中任意一套即可。
2. 先在留出集回放，查看 `recall`、`fusion`、`rerank`、`context`、`selection`、`prompt` 或 `complete`。脚本对照标准引句检查最终送模内容。
3. 在适配集尝试生成草稿。只有标注样本在召回阶段缺失证据，且 `rescueQuery` 能把完整证据带入最终上下文时，脚本才提交修复。用返回的 `proposalId` 替换示例中的 `PATCH_ID`。
4. 在同一留出集对照基线和草稿。保持知识库版本、模型、候选数与提示词预算相同。要固定检索词可在样本提供 `queries`，这也会跳过自动改写和补查。比较新增命中与丢失的证据，再决定是否发布。

```json
{"id":"guide-17","split":"adapt","kb":"KB_ID","question":"断网几天会丢数据？","rescueQuery":"缓存保留时长","topK":5,"evidenceGroups":[[{"docId":"DOC_ID","chunkId":"CHUNK_ID","version":1,"fromCp":0,"quote":"离线缓存保留 72 小时。"}]],"repair":{"kind":"question","searchText":"断网几天会丢数据？"}}
```

```sh
api=http://localhost:9090/api/documind
python3 evaluation/replay_search_feedback.py heldout.jsonl --api "$api"
python3 evaluation/replay_search_feedback.py adapt.jsonl --api "$api" --propose
python3 evaluation/replay_search_feedback.py heldout.jsonl --api "$api" --kinds question --draft PATCH_ID
```

## 预览、发布和撤回

| 请求 | 行为 |
| --- | --- |
| `POST /replay` | 传 `question` 和可选的 `queries`、`topK`、`candidateBudget`。`kinds: []` 关闭所有反馈，省略则沿用线上配置。指定 `draft` 可预览草稿 |
| `POST /proposals` | 写入经过核对的问法和来源。每条来源含 `chunkId`、`version`、`fromCp`、`quote` |
| `POST /proposals/{id}/embedding` | 为启用向量检索的知识库准备区间草稿的向量 |
| `PUT /proposals/{id}?active=true` | 发布。改为 `active=false` 即可停用 |
| `POST /learn` | 自动生成并验证通用问法，通过后发布。下节说明输入和影响 |

[修复服务](../backend/documind-L2-kb/src/main/java/com/documind/kb/service/RetrievalPatchService.java)校验原文和版本。`question` 关联一个原文块。`interval` 关联同一文档版本中至少两个有精确偏移的文本块，按原文顺序提交。`wiki` 需来自同库至少两份文档，另填 `topic` 和 `sectionTitle`。排查已发布修复未生效时，同时检查类型开关和来源是否仍有效。

## 自动学习的边界

[问法学习](../backend/documind-L3-rag/src/main/java/com/documind/rag/service/RetrievalMemoryService.java)对单个知识库执行。模型提出最多两个补查词，服务端在原文中定位新增引句，预览草稿并检查原问题与回归问题。通过检查的问法会自动发布。管理员可以用上面的发布接口停用已发布的词法索引。

适配文件每行提供 `id`、`split: "adapt"`、`kb` 和 `question`。回归文件每行提供 `split: "regression"`、`kb` 和 `question`。每个样本需有同库的 1 至 3 条不同于原问题的回归问句。最终评测集单独保留，避免把评测题写入索引。

```sh
python3 evaluation/replay_search_feedback.py adapt.jsonl --api http://localhost:9090/api/documind --learn --regressions regression.jsonl
```

回放只衡量检索和送模证据。端到端的回答质量见 [DM200 评测](../evaluation/README.md)。
