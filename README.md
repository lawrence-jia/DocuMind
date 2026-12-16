# DocuMind

DocuMind 是独立的知识库检索与问答系统。Java 后端负责文档入库、混合检索、带引用的流式问答和链路追踪，Python DocReader 提供文档解析。

前端将在本仓库的 `frontend/` 下重建，接入范围和验收标准见[前端生成方案](前端生成方案.md)。当前仓库不提供可启动的前端工程。

- 后端 API：`http://localhost:9090/api/documind`。
- 存活探针：`http://localhost:9090/api/documind/health/live`。

本地配置与密钥不提交到仓库。升级后端前备份数据库并检查迁移脚本。解析服务的构建和第三方组件见 [DocReader 说明](backend/docreader/README.md)。

## 文档与产物维护

文档只保留当前规则、架构和可执行操作说明；不堆积一次性迁移记录。常规备份统一使用 `scripts/backup.py` 写入私有 `.backups/`，不散落到 `docker/postgres/`。开发与维护中勿删除业务数据卷或其他项目资源。

Flyway 已应用版本及数据库全量脚本 `docs/database/schema_pg.sql` 必须保留，不属于可删除的中间产物。
