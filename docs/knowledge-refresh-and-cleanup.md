# URL 定时刷新与文件回收（KB-10 / KB-11）

成功刷新以数据库事务完整提交为准：文件引用和元数据、分块、向量、分块任务成功、调度成功摘要、旧文件回收记录一起提交。下载、上传和模型计算在事务外，失败保留旧文件及旧索引。

## 业务流程

```mermaid
flowchart TD
    A[扫描到期调度] --> B[进入有界刷新队列]
    B --> C[工作线程获取有效租约]
    C --> D[下载前登记 running 执行及截止时间]
    D --> E{远程内容变化?}
    E -->|304 或 Hash 相同| F[记录 skipped 并推进下次时间]
    E -->|变化| G[登记 staged 候选键]
    G --> H[按已登记的键上传文件]
    H --> I[领取一次性分块任务并计算向量]
    I --> J[事务内复查任务版本 租约 截止时间]
    J --> K[原子发布文件元数据 分块 向量 成功摘要]
    K --> L[候选记录移除 旧文件登记 pending]
    L --> M[提交后独立清理旧文件]
    H -->|异常| N[本次执行 failed 保留旧版本]
    I -->|异常| N
    J -->|失效或 SQL 失败| N
    N --> O[独立清理未被引用的候选文件]
```

## 源码阅读顺序

1. `KnowledgeDocumentScheduleJob.scan`：提交到专用线程池，真正出队时才获取租约；队列满停止本轮提交，没有已开始任务需要回滚。
2. `ScheduleStateManager.begin`：创建执行记录，写入令牌、旧对象键和整个流程的截止时间。文档正在分块时跳过，禁用/无效调度会留下终态记录。
3. `ScheduleRefreshProcessor.process`：下载；未变更则结束为 skipped。变更时先由 `stage` 写入可恢复的候选对象键，再 `uploadAtKey` 上传，避免上传完成但还未记账时崩溃而找不到新文件。
4. `KnowledgeDocumentTaskService.accept/claim`：任务 ID 沿用本次执行 ID；分块截止时间不超过刷新截止时间，下载耗时也计入上限。
5. `KnowledgeDocumentServiceImpl.executeRefresh`：仅在内存快照替换文件属性，解析新文件、分块、调用模型；失败不会先改掉数据库中的旧文件引用。
6. `KnowledgeDocumentIndexWriter.replace` → `TaskService.complete` → `ScheduleStateManager.publishSuccess`：同一事务发布所有结果，提交前再次检查身份、租约和截止时间。摘要或回收记录 SQL 失败，同样回滚分块、向量和元数据。
7. `KnowledgeFileCleanupJob/Service`：独立线程池消费数据库清理记录。上传/解析/模型失败不会自动重跑；只有存储删除失败会按记录重试。

## 超时、崩溃和租约

执行记录在下载前创建，因此下载或上传期间进程退出，即使还没有分块任务，恢复扫描也能将这次执行结束为 failed。已有分块任务的超时由任务恢复逻辑处理。成功/失败终态不会被迟到线程覆盖。

每分钟恢复一次超时任务，并尝试中断本进程中的过期下载/模型线程。中断属于协作机制；不响应中断的第三方调用可能继续占用工作线程，但截止时间、版本和租约复查会阻止结果发布。线程池关闭时不再接收任务，打断运行任务并移除等待队列，最多等待配置的退出时间。

失去租约时会结束自己的执行记录，不会清掉新持有者的锁或覆盖其调度摘要。成功摘要必须在仍持有有效租约时提交；原子发布成功后不另做一次摘要写回，避免“内容已发布，摘要写回却失败”的窗口。

## 文件回收规则

| 对象/状态 | 清理时机 |
|---|---|
| staged 候选且执行仍有效 | 不清理 |
| staged 候选且执行失败、超时或丢失 | 可以领取清理 |
| 成功发布的新文件 | 移除候选清理记录，保留新文件 |
| 成功发布后被替换的旧文件 | 事务登记 pending，提交后删除 |
| 任何仍被有效文档引用的对象 | 暂缓清理，记录原因 |
| 删除失败或 deleting 领取超时 | 持久记录保留，之后只重试删除 |

清理领取用数据库行锁及 `SKIP LOCKED`；领取事务结束后才请求存储 DELETE，不在数据库事务中等待存储。记录 `attempts`、`last_error`、`next_attempt_time`，完成写回检查领取次数，避免迟到清理线程覆盖较新的领取结果。存储 DELETE 必须幂等，删除已不存在的对象视为成功。

失败候选即使成功删除，也保留 deleted 墓碑并定期再次删除：进程失联或超时后，先前 PUT 仍可能很晚才到达存储端。旧文件成功删除后不再扫描，因为应用不会对这个旧键再次上传。墓碑会持续占用少量元数据并产生周期删除请求；本轮不引入猜测上传最晚时限的自动删除墓碑策略。

## 默认配置

均位于 `rag.kb.schedule`：

| 配置 | 默认值 | 含义 |
|---|---:|---|
| refresh-workers | 4 | 刷新线程数 |
| refresh-queue-capacity | 20 | 等待队列容量 |
| running-timeout-minutes | 30 | 从下载前登记起的全过程上限 |
| shutdown-wait-seconds | 30 | 线程池停机等待时间 |
| cleanup-scan-delay-ms | 60000 | 清理扫描间隔 |
| cleanup-batch-size | 50 | 每轮清理上限 |
| cleanup-retry-seconds | 60 | 删除失败后的重试间隔 |
| cleanup-claim-seconds | 120 | 清理领取有效时间 |
| cleanup-rescan-seconds | 3600 | 失败候选墓碑/仍被引用文件的再次检查间隔 |

回收线程池为 1 个线程、队列容量 1，与刷新线程池独立。队列满不会丢失数据库记录，下次扫描继续处理。

## 升级和验证

已有数据库应停止旧版刷新服务，先执行 `20261028_kb_task_versions.sql`、`20261028_kb_names.sql`，再执行 `20261028_kb_refresh_cleanup.sql`；全新库使用完整 `schema_pg.sql`。本轮只在随机测试 schema 中执行迁移并验证重复执行，未变更正在使用的业务表。

本次定向测试共 33 项全部通过，其中 18 项使用真实 PostgreSQL；未运行全量测试。

定向测试涵盖刷新编排、候选文件路径及类型、解析失败、真实 PostgreSQL 原子回滚、租约失效、下载阶段恢复、写入过程中超时、删除重试、并发领取、清理崩溃、迟到上传、事务提交前不可删除旧文件、线程池队列与关闭、迁移幂等。

```bash
DOCUMIND_TEST_JDBC_URL=jdbc:postgresql://localhost:5432/documind \
mvn -B -ntp -f backend/pom.xml -pl documind-L2-kb -am \
  '-Dtest=ScheduleRefreshProcessorTest,ScheduleLifecycleIntegrationTest,KnowledgeScheduleExecutorTest,PreparedDocumentUploadTest,KnowledgeDocumentChunkingTest#refresh*' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

文件存储和模型使用替身，数据库使用独立随机 schema，结束后回收。不运行全量测试，也未做真实对象存储断网或杀进程演练。逻辑只覆盖升级后的刷新对象，不自动清理无法追溯的历史孤儿文件。
