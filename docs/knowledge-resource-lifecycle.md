# 删除、上传与初始化的资源生命周期（KB-12 / KB-13 / KB-14）

本轮复用 KB-11 的持久文件回收机制。删除或上传失败时，数据库记录能够定位待回收文件；数据库事务不包含存储上传和删除。

## 删除文档

`KnowledgeDocumentServiceImpl.delete` 锁定文档，取消分块任务，结束全部仍为 running 的刷新执行，逻辑删除文档及分块，清理向量和调度配置，并在同一事务登记源文件回收。

日志按审计保留，记录文档 ID、终态、结束时间和失败原因。事务回滚时不会留下可执行的文件回收记录，也不会提前删除源文件。提交后由 `KnowledgeFileCleanupJob` 执行物理删除；失败只重试清理，不重新调用模型。当前不生成图片等衍生资产，后续解析能力接入时要增加其回收。

## 首次上传

`upload` 使用 NOT_SUPPORTED，先校验参数，再预分配文档 ID。`stageUpload` 独立提交候选对象键和截止时间，之后才打开流并上传。

上传成功后用短事务锁定知识库，复查仍存在且初始化完成，再插入文档、同步调度、解除候选清理记录。落库或提交失败时，候选被标记待回收；即使补偿记账失败或进程退出，原先的 staged 记录也可在截止时间后回收。失败候选保留删除墓碑，以覆盖很晚才完成的 PUT。

本地文件输入流及 URL 下载响应、临时文件使用 try-with-resources 管理。URL 使用已有带大小限制的临时下载路径，再按候选键上传。文件大小限制不因这次重构取消。

## 删除知识库

保持非空库必须先删文档的规则。上传落库和删除共用知识库行锁；两个事务在持锁后复查，避免已删除知识库出现有效新文档。上传期间知识库被删除，已上传对象仍由候选记录回收。

Collection 包括软删除记录在内永久保留，不允许复用。清理消息的消费者及事务回查均验证 kbId、已删除状态与 Collection 的准确对应关系；不匹配时拒绝清理。清理消息继续允许失败重试，重复清理同一空间安全。前端删除提示同步说明非空库限制与 Collection 不可复用。

## 知识库初始化

为避免把“数据库回滚”误当作“外部存储回滚”，创建流程先提交知识库记录，预留名称与 Collection，然后调用 `KnowledgeBaseInitializer` 在事务外初始化资源。

```mermaid
stateDiagram-v2
    [*] --> initializing: 创建记录并提交
    initializing --> ready: 目录与向量空间初始化完成
    initializing --> failed: 外部操作失败并记录原因
    failed --> initializing: 到期后领取重试
    initializing --> initializing: 进程退出后领取期限到期
```

初始化采用幂等的目录创建和向量空间 ensure。领取使用数据库条件更新，设置 `next_init_time`；完成写回须匹配本次领取期限，迟到执行不能覆盖新的领取。初始化失败保留 `init_error`，60 秒后允许再次领取；扫描每分钟提交到已有的有界执行器。进程退出留下 initializing，领取期限到期后可恢复。

初始化完成前不能上传，正在初始化时不能删除或修改知识库。失败的库可以删除，删除与后台领取在同一知识库行上串行。前端列表显示初始化状态，悬停失败提示可查看原因。重复初始化不调用 Embedding 模型。

## 迁移与测试

已有数据库在停止旧版服务后，依次执行 `20261028_kb_task_versions.sql`、`20261028_kb_names.sql`、`20261028_kb_refresh_cleanup.sql`、`20261028_kb_resource_lifecycle.sql`；全新库使用完整 schema。旧库默认初始化状态 ready，本轮不会自动盘点历史孤儿资源。

仅运行相关功能测试：20 项全部通过，其中 15 项使用独立随机 PostgreSQL schema；文件、向量管理端和 MQ 使用替身，未做真实存储断网演练。前端只检查本次两个修改文件的 TS/TSX 语法，未运行全量测试或完整前端构建。

```bash
DOCUMIND_TEST_JDBC_URL=jdbc:postgresql://localhost:5432/documind \
mvn -B -ntp -f backend/pom.xml -pl documind-L2-kb -am \
  '-Dtest=KnowledgeResourceLifecycleTest,KnowledgeBaseCleanupOwnershipTest,KnowledgeDocumentChunkingTest#uploadRejectsBadConfigurationBeforeUploadingFile' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

迁移只在隔离测试 schema 验证过重复执行，未应用到业务库。源码修改未暂存、未提交。
