# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

DocuMind 是一个基于知识库的智能问答系统，前后端分离架构。当前代码库为框架骨架，业务代码已被清空，等待重新搭建。

## Tech Stack

| 层 | 技术 |
|---|---|
| 前端 | React 18 + TypeScript + Vite 5 + Tailwind CSS + shadcn/ui + Zustand + React Router 6 |
| 后端 | Spring Boot 3.3 + Java 17 + Spring Data JPA + Spring Security (JWT) + SpringDoc OpenAPI |
| 数据库 | PostgreSQL 16 + pgvector |
| 缓存 | Redis |
| 消息队列 | Kafka |
| 对象存储 | MinIO |
| 前端构建 | Vite（开发代理 `/api` → `localhost:9090`）|

## Commands

### 前端
```bash
cd frontend
npm install          # 安装依赖
npm run dev          # 开发服务器 (localhost:5173)
npm run build        # 生产构建
npm run lint         # ESLint 检查
npm run format       # Prettier 格式化
```

### 后端
```bash
cd backend
mvn spring-boot:run  # 启动开发服务器 (默认 localhost:8080)
mvn compile          # 编译
mvn test             # 运行测试
```

### 数据库
```bash
docker compose -f docker/postgres/docker-compose.yml up -d
# PostgreSQL 16 + pgvector 运行在 localhost:5432
```

### 缓存（Redis）
```bash
docker compose -f docker/redis/docker-compose.yml up -d
# Redis 7 运行在 localhost:6379
# 默认密码：123456（可通过 REDIS_PASSWORD 环境变量覆盖，需与 application.yml 中 spring.data.redis.password 保持一致）
```

## 关键端口与 URL

| 服务 | 地址 | 说明 |
|---|---|---|
| 前端开发服务器 | `http://localhost:5173` | Vite |
| 后端 API | `http://localhost:8080/api/documind` | context-path = `/api/documind` |
| Swagger UI | `http://localhost:8080/api/documind/swagger-ui.html` | |
| PostgreSQL | `localhost:5432` | 用户/密码: `postgres/postgres`，数据库: `documind` |
| Redis | `localhost:6379` | |
| MinIO | `localhost:9000` | Access/Secret: `minioadmin/minioadmin`，Bucket: `documind` |

## 环境变量

### 后端 (`.env` 或环境变量，参考 `backend/.env.example`)
- `SPRING_PROFILES_ACTIVE` — 激活的 profile（`local` / `dev` / `prod`）
- `DB_USERNAME` / `DB_PASSWORD` — PostgreSQL 凭据
- `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD`
- `KAFKA_BOOTSTRAP_SERVERS`
- `JWT_SECRET` / `JWT_EXPIRATION`
- `MINIO_ENDPOINT` / `MINIO_PORT` / `MINIO_ACCESS_KEY` / `MINIO_SECRET_KEY`
- `OPENAI_API_KEY` / `OPENAI_BASE_URL` — Spring AI 配置

### 前端 (`frontend/.env`)
- `VITE_API_BASE_URL` — API 前缀（默认 `/api/documind`）
- `VITE_APP_NAME` — 应用名称

## 架构说明

### 后端结构
`com.documind` 包下按标准 Spring Boot 分层组织：
- `controller` — REST API 层
- `service` — 业务逻辑
- `repository` — 数据访问（Spring Data JPA）
- `entity` — JPA 实体
- `dto` — 请求/响应 DTO（位于 `common/dto`）
- `config` — 安全、WebMVC 等配置
- `exception` — 全局异常处理

已配置依赖：Spring Security + JWT、SpringDoc OpenAPI、MapStruct、Lombok、MinIO SDK。

### 前端结构
- `src/App.tsx` — 根组件，`src/router.tsx` — 路由定义
- `src/stores/` — Zustand 状态管理
- `src/services/` — API 调用（axios，基础 URL 来自 `VITE_API_BASE_URL`）
- `src/hooks/` — 自定义 hooks
- `src/types/` — TypeScript 类型定义
- `@/components/ui/` — shadcn/ui 组件（已安装 15 个基础组件）
- `src/lib/utils.ts` — `cn()` 工具函数（Tailwind class 合并）

## 数据库

Schema 参考 `docs/database/SCHEMA.md` 和 `docs/database/schema_pg.sql`，包含 pgvector 向量字段用于知识库检索。

## Git 提交规范

遵循 `GIT_COMMIT_CONVENTION.md` 中的约定（`feat:`、`fix:`、`refactor:`、`docs:`、`chore:` 等 Conventional Commits）。
