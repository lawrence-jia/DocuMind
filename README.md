# DocuMind

DocuMind 是独立的知识库检索与问答系统。Java 后端负责文档入库、混合检索、带引用的流式问答和链路追踪，Python DocReader 提供文档解析。

[前端工作区](frontend/README.md)位于 `frontend/`，[问答工作区](http://127.0.0.1:5181/chat)和[管理中心](http://127.0.0.1:5181/admin)共用本地端口 5181。普通用户登录后进入问答工作区，管理员只进入管理中心。管理中心提供运行概览、链路追踪、问答反馈、知识库、术语映射、用户管理、操作审计和系统诊断。

## 问答架构

问答、管理端回放和反馈补丁预览共用 [RetrievalPipeline](backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/RetrievalPipeline.java)。首轮向量与关键词召回的证据够用时，直接进入回答。证据不足时扩大召回，仍有缺口再由 [MinimalAgent](backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/MinimalAgent.java) 规划检索词、查找和精读片段。工具只能在当前请求的知识库范围内操作。每一轮都沿用相同的检索实现和原文校验规则。

管理端「检索回放」按当前配置重跑单轮问题。「链路追踪」可按任务 ID 查看历史任务实际执行的步骤、证据变化和停止原因。开启检索诊断后还能逐项核对最终送入模型的引用。

同一请求只在一个节点执行，任一节点都可以接管 SSE 订阅和取消任务。PostgreSQL 保存请求、租约与终态，Redis 保存最新快照和订阅状态。节点离线后保留可恢复的部分文本并标记失败。详见[检索与任务生命周期](docs/02-architecture/04-rag-pipeline.md)和[双实例验证](docs/优化.md)。

## 本地启动

从项目根目录运行，统一复用 `documind-bench1000` 环境。PostgreSQL 使用 `127.0.0.1:5433/documind_bench1000`。启动器只启动已有容器，缺少数据卷时停止。配置、构建、端口与备份见[部署说明](deploy/README.md)。

```bash
./deploy/manage.py start
./deploy/manage.py status
```

- 文档解析由启动器统一管理，DocReader 监听 `127.0.0.1:50051`。
- 后端 API：`http://localhost:9090/api/documind`。
- 存活探针：`http://localhost:9090/api/documind/health/live`。

本地配置与密钥不提交到仓库。升级后端前备份数据库并检查迁移脚本。解析服务的构建和第三方组件见 [DocReader 说明](backend/docreader/README.md)。

## 文档与产物维护

文档只保留当前规则、架构和可执行操作说明；不堆积一次性迁移记录。常规备份统一使用 `scripts/backup.py` 写入私有 `.backups/`，不散落到 `docker/postgres/`。开发与维护中勿删除业务数据卷或其他项目资源。

Flyway 已应用版本及数据库全量脚本 `docs/database/schema_pg.sql` 必须保留，不属于可删除的中间产物。
