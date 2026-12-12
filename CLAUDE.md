# CLAUDE.md

## 项目概况

DocuMind 是一个知识库 RAG 问答系统。React 管理端和聊天页面调用 Java 后端，后端负责异步文档入库、混合检索、带引用的 SSE 问答和链路追踪。文档解析由 Java 解析器和 Python DocReader 协作完成。

- `backend/` 是 Java 17、Spring Boot 3.5 的 Maven 多模块工程。应用入口在 `documind-L4-app`，知识库入库在 `documind-L2-kb`，问答和检索编排在 `documind-L3-rag`。
- `backend/docreader/` 是 Python 文档解析服务。`builtin` 通过 gRPC 调用它，`simple` 在 Java 进程内处理文本格式，`enhanced` 通过 HTTP 调用配置的 MinerU 或 PaddleOCR-VL。
- PostgreSQL 保存业务数据和向量，jOOQ 负责数据访问，Flyway 负责数据库迁移。RocketMQ 投递异步任务，Redis 支持会话和限流，RustFS 等 S3 兼容服务保存文件。
- `frontend/` 使用 React、TypeScript、Vite 和 Zustand，API 封装在 `src/services/`。
- `docker/` 保存各基础组件的 Compose 配置。`docs/02-architecture/` 描述后端、入库、问答和异步任务的实现。

## 本地开发与验证

以下命令在仓库根目录执行。

```bash
mvn -B -ntp -f backend/pom.xml test
python3 scripts/check-persistence-boundaries.py
npm --prefix frontend ci
npm --prefix frontend run dev
```

前端开发地址为 `http://localhost:5173`，Vite 将 `/api` 代理至默认监听 `9090` 的 Java 后端。API 前缀为 `/api/documind`，后端配置项见 [backend/.env.example](backend/.env.example)，解析服务启动方式见 [DocReader README](backend/docreader/README.md)。

Flyway SQL 位于 `backend/documind-L4-app/src/main/resources/db/migration/`。修改数据库结构时新增迁移，并通过 `documind-L0-foundation` 的 `jooq-codegen` Profile 更新受影响的表和记录类型。已应用的迁移文件保留原样。 [后端设计](docs/02-architecture/02-backend-design.md)

提交说明遵循 [GIT_COMMIT_CONVENTION.md](GIT_COMMIT_CONVENTION.md)。
