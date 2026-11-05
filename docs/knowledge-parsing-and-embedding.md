# 解析与模型契约（KB-15 / KB-20）

本轮修复类型与解析边界、模型响应正确性和向量空间校验。KB-16～19 的结构化模型、结构分块、向量专用文本和摄取架构优化暂不实现。

## 类型与解析

上传和刷新通过 `TikaDocumentParser.detectSupportedType` 读取实际内容并复位流，以统一 MIME 支持范围拒绝图片、未知二进制等格式。存储对象的 Content-Type 使用检测结果，文档 `fileType` 优先由真实 MIME 派生，`docName` 保留原名。旧文件名扩展名仍可作为历史数据回退；它不参与新的内容检测。

正文提取由 Tika 原生 AutoDetectParser 注册表路由。PDFParserConfig 通过 ParseContext 传入，关闭 OCR 和内嵌图片提取。文本、PDF、常见 Office、OpenDocument、HTML、RTF 等可解析；Markdown/CSV 当前仍是纯文本摄取，不承诺保留结构。

正文超限抛异常，不截断后报告成功；空正文、扫描件、损坏和加密文件明确失败。已上传且仍被文档引用的源文件保留，供查看和处理；失败的刷新候选以及上传未落库对象继续使用持久清理机制回收。

解析在专用线程池执行，默认 2 个工作线程、队列容量 4、等待上限 60 秒。超时和取消中断任务并清理取消的排队项，不能保证立即终止不响应中断的第三方解析器；有界容量防止无限创建线程。

`GET /knowledge-base/docs/parsing-capabilities` 返回 mimeTypes、ocr、maxChars、timeoutSeconds。前端上传表单读取支持 MIME 集合，说明图片及扫描 PDF 尚不支持 OCR。

配置前缀为 `rag.document.parsing`：`max-chars=2000000`、`timeout-seconds=60`、`workers=2`、`queue-capacity=4`。

## 模型请求及响应

Ollama 的 `/v1/embeddings` 响应必须具有完整且唯一的整数 index，按 index 还原为输入顺序。数量、维度不匹配直接失败，禁止补零。元素须为有限数值；ChunkEmbeddingService 也校验任意 Provider 返回的空元素和非有限值。

统一路由对单块及批量请求使用同一限制，先检查所有文本，避免计算前几批后才发现后面的单块超限。随后串行分批，保留输入顺序；并发许可限制同一进程同时进行的模型批次请求。

配置位于 `ai`：

| 配置 | 默认值 |
|---|---:|
| embedding-batch-size | 32 条 |
| embedding-batch-max-chars | 32000 个 Unicode 码点 |
| embedding-max-concurrent | 4 |

许可最多等待 45 秒，超时则本次任务失败；中断会保留线程中断标志，所有异常路径释放已取得许可。该限制是进程内限制，多实例部署时每实例各自计数。字符预算不是精确 Token 预算，超大单块需要调整分块配置。

模型客户端保留原同步 HTTP 超时（整体 45 秒），关闭连接失败自动重试；不自动重试失败批次，不重新运行整份文档，也不新增分块 MQ 重试。

## 数据库真实维度

PgVectorStoreAdmin 初始化先读取实际 embedding 列类型，要求它与模型声明和 `rag.vector.dimension` 完全一致。即使 HNSW 索引已经存在，也先检查真实维度；不会自动修改列维度或变换已有向量。

索引查找限定实际 t_knowledge_vector 表所属 schema，其他 schema 中的同名索引不能跳过本表初始化。PG 的 vectorSpaceExists 表示共享物理存储的维度及索引就绪，不代表某个知识库已完成初始化；业务归属仍由知识库 init_status 管理。空知识库可以没有向量行。

新环境默认使用 768 维；已有环境在停止写入和分块任务后，可执行 `docs/database/migrations/20261104_embedding_768.sql`。脚本对已是 768 的列幂等，对非空旧维度表或未完成分块任务中止，不补零、不截断。需重新生成旧向量时，应先删除测试向量并重新分块。旧模型 ID 若确实对应 `snowflake-arctic-embed:m-long`，且列已为 768，可执行 `docs/database/migrations/20261104_embedding_model_id.sql` 更新知识库引用，并同步将配置 ID 改为 `snowflake-arctic-embed-768`。启动时检查模型配置及数据库物理维度；实际模型输出仍在调用时检查。

## 定向验证

38 项全部通过，其中 4 项向量空间测试、2 项上传边界测试使用真实 PostgreSQL 随机 schema，其余使用本地解析或可控模型替身；未调用真实模型。两个前端修改文件通过 TS/TSX 语法检查，未运行全量测试或完整前端构建。

```bash
DOCUMIND_TEST_JDBC_URL=jdbc:postgresql://localhost:5432/documind \
mvn -B -ntp -f backend/pom.xml -pl documind-L2-kb -am \
  '-Dtest=DocumentParsingContractTest,EmbeddingContractTest,EmbeddingModelRegistryTest,VectorSpaceContractTest,ScheduleRefreshProcessorTest,KnowledgeDocumentChunkingTest#refresh*,KnowledgeResourceLifecycleTest#unsupportedType*+realMime*' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

PDF、XLSX 测试在内存生成样例；覆盖真实内容识别、伪装扩展名、流复位、扫描/空 PDF、加密和损坏文件、输出上限及协作中断。向量测试覆盖响应排序、非法 index、短向量、非法元素、批次字符预算、并发许可异常释放以及实际数据库维度错配。
