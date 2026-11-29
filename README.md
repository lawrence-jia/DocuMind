# DocuMind

- 前端开发：`http://localhost:5173`，代理 `/api` 到后端 9090。
- 前端容器：`http://localhost:3080`。
- 后端 API：`http://localhost:9090/api/documind`。
- 存活探针：`http://localhost:9090/api/documind/health/live`。

后端由操作者启动；私密配置不进版本库。部署新代码前按产品交付文档备份和迁移数据库，不以“前端已构建”代替后端/API/真实模型验收。

DocuMind 的 RAG 问答由本仓库的 Java 服务、PostgreSQL 查询和 React 页面实现。WeKnora 是行为参考，本仓库的构建、测试和部署无需其源码仓库或运行服务。用于文档解析的 Python DocReader 也从本仓库构建，其中随仓分发的第三方解析组件见 [DocReader 说明](backend/docreader/README.md)。

## 文档与产物维护

文档只保留当前规则、架构和可执行操作说明；不堆积一次性迁移记录。常规备份统一使用 `scripts/backup.py` 写入私有 `.backups/`，不散落到 `docker/postgres/`。开发与维护中勿删除业务数据卷或其他项目资源。

Flyway 已应用版本及数据库全量脚本 `docs/database/schema_pg.sql` 必须保留，不属于可删除的中间产物。
