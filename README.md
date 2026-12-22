# DocuMind

DocuMind 是独立的知识库检索与问答系统。Java 后端负责文档入库、混合检索、带引用的流式问答和链路追踪，Python DocReader 提供文档解析。

[前端工作区](frontend/README.md)位于 `frontend/`，[问答工作区](http://127.0.0.1:5181/chat)和[管理中心](http://127.0.0.1:5181/admin)共用本地端口 5181。普通用户登录后进入问答工作区，管理员只进入管理中心。管理中心提供运行概览、链路追踪、问答反馈、知识库、术语映射、用户管理、操作审计和系统诊断。

## 问答架构

V8 在快速问答与智能推理中统一使用[知识库回答策略](docs/02-architecture/11-evidence-policy.md)。默认只返回可核实的内容。管理员可以为指定知识库开启独立通用回答，部分命中、核验失败或检索故障都不会触发这一分支。

快速问答、管理端回放和反馈补丁预览共用 [RetrievalPipeline](backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/RetrievalPipeline.java)。首轮向量与关键词召回的证据够用时，直接进入回答。证据不足时扩大召回，仍有缺口再由 [MinimalAgent](backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/MinimalAgent.java) 规划检索词、查找和精读片段。工具只能在当前请求的知识库范围内操作。每一轮都沿用相同的检索实现和原文校验规则。

只有[智能推理](docs/02-architecture/06-keel-agent.md)调用 Keel，由 Keel 管理会话、记忆和工具循环。V8 通过 `RetrievalPipeline.searchFresh` 检索，保留跨轮来源编号。JEV 在首轮判断证据是否齐全，模型准备继续搜索时按需评估新增收益，回答前核验具体事实和引用。详见 [JEV 判断条件与性能记录](docs/02-architecture/07-jev-agent.md)。

管理端「检索回放」按当前配置重跑单轮问题。「链路追踪」可按任务 ID 查看历史任务实际执行的步骤、证据变化和停止原因。开启检索诊断后还能逐项核对最终送入模型的引用。

同一请求只在一个节点执行，任一节点都可以接管 SSE 订阅和取消任务。PostgreSQL 保存请求、租约与终态，Redis 保存最新快照和订阅状态。节点离线后保留可恢复的部分文本并标记失败。详见[检索与任务生命周期](docs/02-architecture/04-rag-pipeline.md)和[双实例验证](docs/优化.md)。

## 本地启动

本机已按部署说明完成构建后，从项目根目录运行，复用 `documind-bench1000` 环境。PostgreSQL 使用 `127.0.0.1:5433/documind_bench1000`。启动器只启动已有容器，缺少数据卷时停止。配置、构建、端口与备份见[部署说明](deploy/README.md)。

```bash
./deploy/manage.py start
./deploy/manage.py status
```

- 文档解析由启动器统一管理，DocReader 监听 `127.0.0.1:50051`。
- 后端 API：`http://localhost:9090/api/documind`。
- 存活探针：`http://localhost:9090/api/documind/health/live`。

本地配置与密钥不提交到仓库。升级后端前备份数据库并检查迁移脚本。解析服务的构建和第三方组件见 [DocReader 说明](backend/docreader/README.md)。

## 验证与维护

[文档目录](docs/README.md)按开发任务组织。[开发复盘](docs/DocuMind开发复盘.md)记录关键故障、改进和验证结果。

- [16 张项目图解](docs/diagrams/README.md)串起文档入库、在线问答、多实例运行和 DM200 测评，附自测题与源码入口。
- [架构总览](docs/02-architecture/01-overview.md)涵盖后端分层、文档发布、检索与异步任务。每轮检索冻结一份证据快照，充分性判断、工具决策和回答共用同一轮的证据。可通过 `snapshotId` 核对实际送出的引用。
- [DM200 测评](evaluation/README.md)使用 200 道固定题。V7 智能推理（4 并发，干净版全量基座合并 24 道定向修复复测）在 180 道可回答题中有据正确 **155/180（86.11%）**、Recall@5 **82.50%**、证据充分率 **92.22%**，20 道无答案题 **0/20** 无依据断言；最终成功请求平均耗时 **13.30 秒**，P50 **10.00 秒**，P95 **34.88 秒**。原始语料、回答、链路和判分只在本机留存。
- [并发与故障验证](docs/优化.md)使用隔离的双 JVM 和本地模型替身，覆盖幂等、接管、取消、过载与节点退出。真实模型时延见 DM200 记录。

数据库结构由 [Flyway 迁移目录](backend/documind-L4-app/src/main/resources/db/migration)维护。保留已应用的脚本，结构变更新增迁移。`scripts/backup.py` 默认将本地备份写入私有 `.backups/bench1000/`。备份、数据卷与部署密钥独立于构建产物。
