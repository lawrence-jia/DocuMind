# 知识库 KB-01～KB-08 回归测试

测试类：`KnowledgeChunkServiceIntegrationTest`。

在项目根目录运行：

```bash
DOCUMIND_TEST_JDBC_URL=jdbc:postgresql://localhost:5432/documind \
  mvn -B -ntp -f backend/pom.xml test
```

连接用户和密码默认均为本地开发值 `postgres`，可通过
`DOCUMIND_TEST_DB_USER`、`DOCUMIND_TEST_DB_PASSWORD` 覆盖。
目标数据库需要已经安装 pgvector，测试账号需要创建 schema 的权限。
未设置 `DOCUMIND_TEST_JDBC_URL` 时，这组集成测试会跳过，不能将跳过当作通过。

测试使用真实 MyBatis-Plus Mapper、JdbcTemplate、Spring 事务代理和 PostgreSQL，
外部模型、文件和 MQ 发送使用可控替身，不依赖 Ollama、Redis、MQ 或 Web 服务。
使用替身是为了稳定制造模型失败和计算期间并发修改，验证数据库行为。

每次运行创建随机命名的 `kb01_*` schema，建立七张测试表并在结束后删除该 schema。
不会更新 `public` 下的业务表；进程被强制终止时可能留下测试 schema，需要手动核对清理。
测试向量为 3 维，验证维度校验和 pgvector 真实 SQL；并不代表已经验证真实模型的 1536 维响应。

覆盖范围：

- 新增分块、文档计数和向量；启用/禁用状态下编辑都同步更新向量。
- 单条/批量及文档启停均保留向量、不调用模型；频繁切换时向量 xmin 不变。
- 文档总开关不覆盖 Chunk 个人开关，文档禁用时允许修改个人选择。
- 模型失败、错误维度、真实向量 SQL 插入/更新/删除失败时的数据回滚。
- 批量第二个状态更新失败时整批回滚。
- 模型调用时不存在数据库事务；外层事务会被 Spring 代理挂起。
- 模型计算期间正文被修改、分块被删除、文档被禁用或模型配置变化时拒绝过期结果。
- 并发人工新增的序号和计数、非法序号、重复 ID、跨文档请求。
- Collection 范围内删除，以及 upsert 不允许占用其他 Collection/文档的向量。

新增检索验证：关联知识库、文档、分块的状态，在 LIMIT 前过滤，覆盖最相似的分块被禁用、
整篇文档禁用、逻辑删除、跨空间、孤儿向量和正文副本过期。当前精确排序作为正确性基线，
不宣称已经验证大规模 HNSW 过滤性能。

历史缺失向量不会在启停时自动补算：显式保存分块正文可修复，正文不变也会重建。
旧版已覆盖的 Chunk 个人禁用选择无法可靠自动推断，需管理员确认。

边界：MQ/定时任务统一版本控制是 KB-05。
本次人工维护的行锁与复查不代替后续异步任务的统一并发协议。
数据库集成测试不代替前端浏览器验收或真实模型联调。


## KB-03 分块配置回归

- `documind-L1-doc` 的 `DocumentChunkingServiceTest`：23 个算法/参数用例，不依赖数据库。
- `KnowledgeDocumentChunkingTest`：9 个业务入口用例，真实解析器/切分器 + Mapper、文件解析替身；确认执行器使用配置，上传/编辑拒绝错误参数，空文档和历史错误配置不会先删除旧数据。
- 上面的 Maven 命令会同时运行这两组测试，以及 KB-01/02 的真实数据库测试。
- 分块单位为 Unicode 码点，不是真实 Token 数；`chunkSize=-1` 保留整篇文本。模型 Token 上限预检尚未接入。
- 本轮没有浏览器自动化或真实模型联调。文档重新分块的本地原子发布已由 KB-04 实现；任务幂等和并发版本协议已由 KB-05/06 实现。


## KB-04 原子重建回归

`KnowledgeChunkServiceIntegrationTest` 另含 11 项重建用例，使用真实 Mapper、PgVector JDBC、Spring 事务代理与数据库约束故障：

- 模型计算在事务外完成，计算期间旧结果仍可检索；成功后只检索到完整新结果，文档与成功日志计数一致。
- 解析、空正文、模型离线和错误维度不触碰旧索引。
- 删除旧向量，以及插入新块、新向量、更新文档状态、写成功日志任一步 SQL 失败时，旧块逻辑删除及所有新写入一起回滚。
- 失败后旧向量和旧分块仍能关联检索，旧文档计数保持，任务及文档状态记录失败。
- 调用方已有事务时挂起它，避免模型请求占用写事务；成功发布独立提交。

事务保证限定于当前同一 PostgreSQL 数据源，不代表外部向量服务的分布式事务或完整 MQ 幂等保障。


## KB-05 / KB-06 任务协议回归

- `KnowledgeChunkServiceIntegrationTest` 通过真实事务与线程屏障验证任务只能领取一次，旧线程迟到不能覆盖新数据/状态，超时/崩溃标为失败且不再执行；覆盖调度租约、文件切换、人工维护冲突、删除、提交事务回滚和数据库迁移重复执行。
- `TransactionMessageTest` 使用当前 RocketMQ 工具执行实际消息转换，覆盖字节/string/map/object 回查、本地提交/回滚反馈、未知状态和事务闭包清理。
- `KnowledgeDocumentChunkConsumerTest` 验证 maxReconsumeTimes=0，解析错误与执行异常均返回、不要求 MQ 重投，并清理用户上下文。
- `ScheduleRefreshProcessorTest` 验证失败不误报调度成功、不保留未引用候选文件，任务 ID 精确对应调度执行记录。

运行命令与上面相同；没有设置数据库环境变量时，真实数据库测试跳过。
本轮不启动真实 Broker/真实模型，没有进行部署断网或杀进程实验；MQ 工具转换和消费者策略测试不等同于真实 Broker 联调。
本机业务库未迁移，部署前按 `docs/knowledge-task-lifecycle.md` 执行升级步骤。

当前验证结果：169 项测试全部通过，无失败、错误或跳过。其中真实 PostgreSQL 集成测试 110 项；运行时必须提供上面的数据库环境变量。


## KB-07 / KB-08 配置与调度回归

- `EmbeddingModelRegistryTest`：明确拒绝未知/禁用/错维度/未实现 Provider，验证 ID、底层模型别名、默认模型与实际路由。
- PostgreSQL 集成用例：名称规范化与数据库唯一性、并发创建/重命名、Collection 永久保留、已有分块/残留向量/运行任务的模型切换限制、同模型别名规范化与旧计算结果拒绝。
- 调度用例：上传/编辑共用校验、首次启用补建、关闭与文档启停、Cron 下一时间更新、URL 变更清基线、旧租约拒绝回写、字段清空/省略、调度新增/更新/停用失败时文档与版本回滚。
- 迁移用例：名称冲突中止、冲突处理后的规范化和脚本重复执行。测试不修改业务 schema。

新规则与升级顺序见 `docs/knowledge-config-and-schedule.md`。KB-09 按用户决定维持直接覆盖人工修改，不实现额外保护。
