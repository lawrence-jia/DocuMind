# DocuMind 分块后五阶段

参考桌面 WeKnora 源码提交 `cbdcebabf48c5ee2d6868b370326aa8341703f62`：
`internal/application/service/knowledge_process.go` 的 `processChunks`、`knowledge_post_process.go` 的后处理编排，以及图片多模态、摘要、Wiki 批处理实现。保留 DocuMind 的 Java/Web、PostgreSQL/pgvector 与已有消息队列边界。

```mermaid
flowchart TD
  A[切块结果：原文切片、标题上下文、来源坐标] --> B[1 清洗与版本检查，清理旧切片/索引/图谱]
  B --> C[2 全量切片先落库：父块和文本块]
  C --> D[3 配额预留，200 块一窗向量化/索引]
  D --> E[原子发布可检索版本]
  E --> F[4 图片 OCR/Caption 异步任务]
  F --> G{所有图片达到终态}
  G --> H[5 finalizing：原子登记增强任务与 pending 计数]
  H --> S[摘要与画像]
  H --> Q[问题批次]
  H --> T[自动标签]
  H --> R[逐块实体/关系]
  H --> W[知识库防抖 Wiki 批次]
  S & Q & T & R & W --> I[每个任务只扣减一次]
  I --> J{pending = 0}
  J --> K[completed，保留局部失败诊断]
```

## 实现与数据契约

- `KnowledgeDocumentIndexWriter` 负责前 3 阶段。清理 NUL 与孤立 UTF-16 代理项；解析阶段先通过映射编辑清洗，保持来源位置一致。落库前的最后清洗若改变正文，会清空失效坐标，避免伪造定位。文件 hash、来源定位和原文 `Content` 合同延续此前实现。
- 先校验任务/版本、知识库与模型配置，事务内清理旧切片、向量、实体/关系、标签归属及 Wiki 来源，预留配额并插入全部切片。尚未发布的行 `published=false`，检索不会看到半成品。父子模式只给父块串前后指针；平级模式给文本块串指针。
- Embedding 在事务外按 **200 个文本块**窗口执行；输入为文档标题、ContextHeader、context_body/Content，向量库正文仍保留 Content。父块不向量化，全文索引也通过现有部分索引排除父块。窗口写入在短事务内复查版本。失败删除本轮未发布切片与索引，并释放预留配额。
- `vectorEnabled`、`keywordEnabled` 可以分别关闭。即使两者都关闭，源切片仍然落库，摘要、标签、图谱和 Wiki 可以继续。向量关闭时不要求 Embedding 模型，也不在检索阶段调用 Embedding。
- `ImageEnrichmentService` 沿用持久图片 outbox、OCR/Caption 工作任务和来源锚点。最后一个图片任务结束后才登记统一后处理。失败耗尽重试后记录诊断并继续收尾；不会提前把文档标成功。OCR/Caption 子块保留 `ParentChunkID`，向量关闭时同样可持久化。
- `DocumentPostprocessingService` 是持久扇出/汇总器。一次文档版本只登记一组任务；进入 `finalizing`、计数及全部子任务在同一事务提交。每条任务有独立租约、续期、退避重试与终态 CAS；只有第一次终态转换扣减计数。根任务直到计数归零才成功。
- 摘要：读取已发布的 text/image_ocr/image_caption，跳过纯图片占位文本，使用开头最多 **8,000 个 Unicode 字符**；保存摘要、主旨、主题、文档类型和典型问题画像，并创建带真实证据 ID 的摘要索引。
- 问题：仅选有正文的 text 块，跳过纯图片链接，按 **最多 20 块**与字符预算双重限制分批；限制每块问题数量，将问题作为指向真实来源块的衍生索引。所有生成文本保留源块 hash 复查。
- 自动标签：知识库内按规范化名称去重，支持限制只能选择既有标签，保存文档版本归属。
- 图谱：逐个有正文的来源块提取实体及明确关系；实体必须在原文出现。保存到 PostgreSQL 原生实体/关系表并保留来源 chunk；汇总结束时生成跨页 `relation_chunks`。这是本项目的图谱存储适配；已有 LightRAG 显式回填接口保留，不自动重复付费构图。
- Wiki：知识库级防抖、数据库租约、最多 8 篇同模型文档合批；携带已有有效 Wiki 页面融合更新，保存页面版本与源文档版本绑定。批次真正提交后才结束对应文档的 Wiki 子任务。删除或重解析撤回来源时，受影响页面会隐藏，等待后续导入融合。取消在途任务保留已提交的 Wiki 页面。Wiki 生成是摘要资料融合，并非全文逐字转换。

## 状态、取消和配额

文档状态为 `running → finalizing → completed`；兼容历史 `success`。主流程错误为 `failed`，显式取消为 `cancelled`。可选增强重试耗尽时仍完成导入，但 `processing_errors` 和任务状态保留失败原因；不能把 `completed` 当成每一项增强都成功。

重解析、删除、取消及模型/配置变更均有当前任务、版本、启用状态与来源 hash 检查；陈旧网络结果不能发布。主任务期限防止永久运行；取消或超时会关闭当前轮次未结束的子任务，清理暂存切片和未提交配额。切换检索可见性、修改文档配置时，保留已发布内容的解析版本。模型调用不持有数据库写事务。

目前 DocuMind 没有租户实体，配额按现有工作区作用域 `default` 隔离，未伪造租户 ID。账本统计活动切片与索引的估算字节，包括向量维度、UTF-8 正文和全文索引开销；它不是数据库磁盘账单或对象存储资产大小。预留/调整使用作用域行锁，避免并发上传穿透配额；0 表示不限额。

## 配置与管理入口

知识库列表的「文档处理」支持向量、全文检索，以及摘要/问题/自动标签/图谱/Wiki 开关与已配置 Chat 模型选择，并展示 Wiki 页面来源。点击文档状态打开独立的入库进度，查看当前轮次的提取、切块、索引、图片与增强状态，以及失败原因、摘要和标签。此入口可以取消当前轮次，失败或取消后可重新入库。

知识库 `POST /knowledge-base`、`PUT /knowledge-base/{id}` 支持：

```json
{
  "vectorEnabled": true,
  "keywordEnabled": true,
  "enrichmentConfig": "{\"modelId\":\"custom-chat\",\"summary\":true,\"questions\":true,\"autoTag\":true,\"graph\":true,\"wiki\":true,\"wikiDebounceSeconds\":15}"
}
```

全局 `rag.document.enrichment` 作为缺省值；知识库配置覆盖同名字段。运行中文档禁止切换处理配置，保存后配置对后续导入/重解析生效，不追溯计算旧文档。外部模型必须在服务端配置且启用。

管理接口：

| 接口 | 作用 |
| --- | --- |
| GET `/knowledge-base/docs/{id}/processing` | 当前轮次状态、阶段、图片与增强任务统计、摘要画像、标签与错误 |
| POST `/knowledge-base/docs/{id}/cancel-processing?version={version}` | 取消当前主任务及子任务，阻止在途结果发布 |
| GET `/knowledge-base/{id}/wiki` | 有效 Wiki 页面及来源文档/版本 |
| GET `/knowledge-base/{id}/tags` | 标签及文档计数 |
| GET `/knowledge-base/{id}/extracted-graph` | 本流水线抽取的带来源实体/关系 |
| GET/PUT `/knowledge-base/storage-quota` | 工作区索引估算配额与使用量；写入体 `{"quotaBytes":...}` |

这些新增管理接口要求 admin。持久化通过 **V9__post_chunk_workflow.sql**；本次验证使用临时数据库，未迁移业务数据库。

## 验证

真实 PostgreSQL/pgvector 测试覆盖先落库、200/200/1 窗口、父块排除、无索引落库、第二窗口失败回滚、配额并发预留、图片失败收尾、OCR 参与摘要、问题 20/20/1 分批、五类扇出、并发计数、重复投递、Wiki 两篇文档防抖合批及旧版本防覆盖。模型响应采用受控替身，未调用商业模型。

本轮结果：后端全套与独立迁移检查合计 446 项，441 通过、5 条件跳过；跳过项依赖未启用的外部集成环境。前端 TypeScript、相关组件 ESLint、生产构建通过；三组浏览器流程（资源与来源定位、自适应切块、分块后编排）通过。
