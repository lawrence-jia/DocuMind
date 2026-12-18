# CLAUDE.md

## 项目概况

DocuMind 是独立的知识库检索与问答系统。[React 前端](frontend/README.md)按角色分为问答工作区和管理中心。

- `backend/` 是 Java 17、Spring Boot 3.5 的 Maven 多模块工程。应用入口在 `documind-L4-app`，知识库入库在 `documind-L2-kb`，问答和检索编排在 `documind-L3-rag`。
- `backend/docreader/` 是 Python 文档解析服务。`builtin` 通过 gRPC 调用它，`simple` 在 Java 进程内处理文本格式，`enhanced` 通过 HTTP 调用配置的 MinerU 或 PaddleOCR-VL。
- PostgreSQL 保存业务数据和向量，jOOQ 负责数据访问，Flyway 负责数据库迁移。RocketMQ 投递异步任务，Redis 支持会话和限流，RustFS 等 S3 兼容服务保存文件。
- `deploy/` 管理本机部署，`docker/` 保留独立组件的测试配置。`docs/02-architecture/` 描述后端、入库、问答和异步任务的实现。

## 本地开发与验证

以下命令在仓库根目录执行。

```bash
mvn -B -ntp -f backend/pom.xml test
python3 scripts/check-persistence-boundaries.py
python3 -m unittest discover -s evaluation
python3 -m unittest discover -s scripts
(cd frontend && npm run typecheck && npm run lint && npm test)
```

Java 后端默认监听 9090，API 前缀为 `/api/documind`，本机配置见[部署说明](deploy/README.md)和[变量模板](deploy/.env.example)，解析服务启动方式见 [DocReader README](backend/docreader/README.md)。

Flyway SQL 位于 `backend/documind-L4-app/src/main/resources/db/migration/`。修改数据库结构时新增迁移，并通过 `documind-L0-foundation` 的 `jooq-codegen` Profile 更新受影响的表和记录类型。已应用的迁移文件保留原样。 [后端设计](docs/02-architecture/02-backend-design.md)

提交说明遵循 [GIT_COMMIT_CONVENTION.md](GIT_COMMIT_CONVENTION.md)。
