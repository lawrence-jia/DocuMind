# DocuMind 自适应分块与检索上下文重构

本次将 WeKnora 的分块与合并逻辑改写为 Java，并接入 DocuMind 的 PostgreSQL、图片异步任务和管理页面。没有运行或封装 Go 分块服务。
参考本地 WeKnora 提交：`cbdcebabf48c5ee2d6868b370326aa8341703f62`。MIT 声明见 `backend/licenses/`，同时随 L1-doc JAR 打包。

> 后续行为对齐见 [WEKNORA_CHUNK_PARITY.md](WEKNORA_CHUNK_PARITY.md)。当前算法核为 `WeKnoraSplitter` / `WeKnoraLegacy`，`AdaptiveSplitter` 负责原文契约适配。

## 主链路

```mermaid
flowchart TD
    A[各解析引擎统一 Markdown] --> B[格式归一化与 SourceBlocks 对齐]
    B --> C[文档画像：标题、编号、章节、代码、语言]
    C --> D[heading → heuristic → recursive/legacy]
    D --> E[结果校验；不合格时回退]
    E --> F{父子模式}
    F -- 否 --> G[文本块与独立 ContextHeader]
    F -- 是 --> H[父块内再次自适应切子块]
    H --> I[父块只保存数据库]
    H --> G
    G --> J[原文内容与 Unicode 偏移 / SourceLocators]
    J --> K[标题 + ContextHeader + Content 建索引]
    K --> L[图片 OCR / Caption 挂到文本子块]
    L --> M[可选摘要、问题和实体关系增强]
    K --> N[向量 + 全文 + 可选文档图谱召回]
    N --> O[RRF；配置时执行 Rerank]
    O --> P[父块回捞 / 短块邻居 / RelationChunks]
    P --> Q[当前正文校验重叠合并，保存完整来源快照]
```

切分算法不调用 LLM。Embedding、图片识别与可选的摘要/问题/关系抽取属于后续阶段。
原有提取阶段的表格规整、`resource://` 图片资产化、文件 hash 与 SourceBlocks 保持接通。

## 源码对应

| WeKnora 参考 | DocuMind 实现 |
| --- | --- |
| `chunker/strategy.go`、`profiler.go` | `L1-doc/.../WeKnoraSplitter.java`：画像、候选链、校验与回退诊断 |
| `heading_splitter.go`、`heading_hierarchy.go` | 标题骨架、面包屑索引、内部递归、相邻小块合并 |
| `heuristic_splitter.go`、`patterns.go` | 分页符、章节、编号、大写短行、分隔线、页脚、空行边界与贪心装箱 |
| `splitter.go`、`tokens.go`、`budget.go` | 原子保护、递归分隔符、语义重叠、字符与 Token 估算预算 |
| `knowledge_index_content.go` | `KnowledgeChunkDO.buildIndexContent()`；所有自动、图片与人工维护路径共用 |
| `chat_pipeline/merge.go`、`merge_expand.go` | `KnowledgeRetrievalContext`；排序后补全与合并 |
| `image_multimodal.go` | `ImageEnrichmentService`：OCR/Caption → text → parent_text，两跳且保留识别正文 |
| `graph.go` 的实体来源块关系展开 | `DocumentPostprocessingService.publishGraph()`：实体关系两端来源块的笛卡尔积 |

## 切分规则与数据契约

`auto` 根据画像选择候选链，并非每篇文档都固定执行三种算法：

- 标题至少 3 个且标题密度大于 0.005 时，尝试 `heading`。
- 结构标记至少 5 个，或存在分页符/章节标记时，尝试 `heuristic`。
- 最后使用 `legacy` 递归实现；显式 `recursive` 是该实现的公开入口。
- 空结果、过大单块、过多极小块、整体过小或块长超过两倍目标，会记录回退原因。最后一层保证有结果，软目标允许被受保护结构超过。

`Content` 始终是**最终规范化 Markdown 的原样切片**，`end - start` 等于 Unicode 码点数。Java UTF-16 下标不作为公共坐标。
`ContextHeader` 单独存标题面包屑；`context_body` 仅在需要补充表头等派生内容时保存 Go 的展示正文，否则为空。索引使用文档标题与 `ContextHeader + "\n\n" + trim(context_body 或 Content)`，空标题或空上下文不添加相应分隔。
向量表的 `content` 仍保存原文，Embedding 单独使用 `embeddingText`。全文检索使用相同的 `index_content`。

表格续块由与 Go 相同的 headerTracker 补充列头，展示正文保存在独立 `context_body`，`Content` 只保留来源切片。legacy 对超长单元与合并有 7500 字符护栏；`chunkSize` 是软目标，分隔符耗尽时允许超目标块。Token 预算使用语言比例 × 0.9，在切分前压低有效块长，之后再次强制预算；未设置 TokenLimit 时不执行通用预算。Token 上限是估算，不是模型分词器的精确 Token 数。

只有解析器实际给出 SourceBlocks 的部分才有页码/矩形等物理定位；不补造缺失坐标。人工修改正文时清空失效的原文偏移和定位。上述切片保证不等于 OCR 或文档提取准确率保证。

默认配置：

```json
{
  "chunkSize": 512,
  "overlapSize": 80,
  "tokenLimit": 0,
  "enableParentChild": false,
  "parentChunkSize": 4096,
  "childChunkSize": 384,
  "separators": ["\n\n", "\n", "。"],
  "languages": []
}
```

父子模式使用 4096 字符父块与 384 字符子块，子块重叠为 `childChunkSize / 5`，默认 76 字符。父子各自运行自适应策略，合并面包屑后重新限制预算。只有一个原样子块时不额外存父块。父层和各父块内的策略选择均进入诊断记录。
父块不进入向量或全文候选；图片任务挂到包含对应图片引用的 `text` 子块。

## 检索合并

向量、全文和可选 LightRAG 文档证据先融合排序；配置了 Rerank 时再重排，失败保留 RRF 排名。此后才执行上下文扩展：

1. 普通子块补回 `parent_text`；图片识别块可经 `text` 两跳回到父块，并保留 OCR/Caption 正文。
2. 文本上下文少于 350 字符时沿前后指针扩展，参考 850 字符预算保留中心命中块。
3. 根据 `relation_chunks` 获取最多 8 个同文档关联块；生成的问题或摘要索引则解析回 `evidence_chunk_ids` 对应的原始证据。
4. 只使用当前数据库正文验证包含与重叠关系，不使用历史偏移拼接人工改写后的内容。重复证据合并并保留所有命中 ID、上下文 ID 和定位。

所有查找重新执行知识库空间、文档、块、父块及祖父块的有效性过滤；不信任关联字段中任意指向其他文档的 ID。
引用快照增加 `matchedChunkIds` 与 `contextChunkIds`，定位可覆盖最终上下文中使用的多个原文块。生成索引命中后的引用主块指向原始证据。

**基础设施适配**：现有部署使用 PostgreSQL `ts_rank_cd` 全文排序，并提供中文字符/二元词展开；它不是 BM25 算法，不伪装为 BM25 或余弦距离。全文候选的 `distance` 为 null，排序分单独保存。LightRAG 继续提供文档级证据；其远端图节点 ID 不冒充业务 chunk ID。

## 可选增强

`rag.document.enrichment` 默认全部关闭。开启需要一个已配置且启用的 Chat 模型 ID：

```yaml
rag:
  document:
    enrichment:
      model-id: custom-chat
      summary: true
      questions: true
      graph: true
      questions-per-chunk: 3
      max-input-chars: 24000
      lease-seconds: 600
      max-attempts: 3
```

摘要使用文档开头最多 8,000 个 Unicode 字符（包含图片 OCR/Caption），同时生成画像；问题按最多 20 个文本块一批生成。图谱按来源块并发提取，登记实际出现的实体与明确关系，再构造跨页关联。摘要/问题作为增强索引，正文证据仍来自原始块。自动标签与知识库防抖 Wiki 也已接入，详见 [分块后五阶段](WEKNORA_POST_CHUNK_WORKFLOW.md)。

任务与发布事务一起登记，文本及图片发布完成后运行。独立的两个工作线程不阻塞调度器；数据库领取、租约续期、限次重试与版本校验防止重复或陈旧发布。模型调用不持有数据库写事务。提交前复核文档版本、源块 hash、模型空间与任务租约；增强子任务持久化并原子汇总；文档在 `finalizing` 等待全部子任务到达终态，计数归零后才进入 `completed`。

管理页面的提取结果可查看增强任务状态；查询接口为 `GET /knowledge-base/docs/{id}/enrichment-jobs`。
Rerank 使用 `ai.rerank` 中的模型与完整 `/rerank` 地址，兼容文本协议的 `results[index,relevance_score]`；配置示例与环境变量已加入模板。

## 页面与迁移

上传和编辑页面共享有类型的配置：整数、父子开关、JSON 字符串数组分别校验。提供 `auto/heading/heuristic/recursive`，保留历史配置的读取。
“提取结果 → 分块预览”使用已保存配置，展示父子块、上下文、码点范围、来源与回退诊断，不发布分块或请求 Embedding。接口为 `POST /knowledge-base/docs/{id}/chunk-preview`，可以传 `strategy/config` 预览另一组参数；响应最多展示前 200 个子块与 200 个父块，同时返回完整计数。

V7 新增父子关联/邻居/证据/全文索引字段、诊断记录和可选增强任务表。既有正数窗口配置转为 `auto`，尽量保留原长度与重叠；明确 `chunkSize=-1` 的历史“不分块”配置继续保留。迁移不替换已有正文和向量。

**已有文档需要重新分块才会生成新的父子结构与向量上下文。** 本次仅在独立临时 PostgreSQL 测试迁移，没有迁移业务数据库或触发业务文档重建。

## 验证

- 自适应层级、质量回退、嵌套标题、Unicode/emoji/特殊换行、受保护结构、表格续块、Token 估算预算与父子坐标测试。
- 100 组固定种子的混合 Markdown 验证原文切片与非空白内容覆盖。
- 真实 PostgreSQL 检查父块排除、祖父块权限过滤、中文全文召回、当前正文合并、跨文档关联隔离、原始证据回捞、增强任务幂等/租约/版本与全文摘要归并。
- Flyway 真实数据库验证旧版本升级、历史配置转换、原始内容保留、不兼容结构拒绝与未来版本拒绝。
- 浏览器验证配置保存回显、父子开关、分块预览和 multipart 上传；回归图片资源鉴权、附件与页图高亮。

初次重构验证记录（后续行为对齐见上述新文档）：常规后端套件 290 项通过、5 项环境用例跳过；另 3 项真实 Flyway 迁移测试通过。前端 TypeScript、生产构建与相关组件 ESLint 通过，两个 Chrome 浏览器流程通过。可选增强的模型输出使用受控测试替身，Rerank 使用本地 HTTP 协议测试；没有调用生产模型或商业 API。
