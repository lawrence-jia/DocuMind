# DocuMind PostgreSQL Docker

本地开发环境的 PostgreSQL 数据库容器（含 pgvector 扩展）。

## 目录结构

```
docker/postgres/
├── docker-compose.yml   # Docker Compose 配置
├── .env                 # 环境变量（敏感信息，不提交 Git）
└── README.md            # 说明文档
```

## 镜像说明

- 基础镜像：`pgvector/pgvector:pg16`
- 包含 PostgreSQL 16 + pgvector 扩展
- 无需手动安装 pgvector 扩展

## 快速开始

### 1. 启动数据库

```bash
cd docker/postgres
docker compose up -d
```

### 2. 验证启动

```bash
# 查看容器状态
docker compose ps

# 查看日志
docker compose logs -f

# 测试连接
docker exec -it documind-postgres psql -U postgres -c "SELECT version();"

# 验证 pgvector 扩展已加载
docker exec -it documind-postgres psql -U postgres -c "SELECT * FROM pg_extension WHERE extname = 'vector';"
```

### 3. 创建应用数据库

**注意：** 容器启动后**不会自动创建**应用数据库，需要手动创建。

```bash
# 创建 documind 数据库
docker exec -it documind-postgres psql -U postgres -c "
CREATE DATABASE documind 
  WITH 
    ENCODING = 'UTF8'
    LC_COLLATE = 'en_US.utf8'
    LC_CTYPE = 'en_US.utf8'
    TEMPLATE = template0;
"

# 验证创建成功
docker exec -it documind-postgres psql -U postgres -c "\l"
```

### 4. 连接数据库

| 方式 | 连接信息 |
|------|----------|
| **本地应用** | `jdbc:postgresql://localhost:5432/documind` |
| **用户名** | `postgres` |
| **密码** | `postgres`（见 `.env`） |
| **DBeaver/DataGrip** | Host: `localhost`, Port: `5432`, DB: `documind` |

### 5. 停止数据库

```bash
docker compose down
```

### 6. 保留数据停止（推荐）

```bash
docker compose down --volumes  # 删除数据卷
# 或
docker compose stop           # 仅停止，保留数据
```

## 数据持久化

- 数据存储在 Docker 卷 `postgres_data` 中
- 即使删除容器，数据仍然保留
- 如需完全清理：
  ```bash
  docker compose down --volumes
  ```

## 环境变量

| 变量 | 默认值 | 说明 |
|------|--------|------|
| `POSTGRES_USER` | `postgres` | 数据库用户名 |
| `POSTGRES_PASSWORD` | `postgres` | 数据库密码 |

**注意：** 移除了 `POSTGRES_DB`，不再自动创建应用数据库。

## 手动创建数据库

### 方式 1: 使用 psql 命令行

```bash
docker exec -it documind-postgres psql -U postgres -c "CREATE DATABASE documind;"
```

### 方式 2: 使用 SQL 文件

```bash
# 创建 init-db.sql
cat > init-db.sql << EOF
CREATE DATABASE documind 
  WITH 
    ENCODING = 'UTF8'
    LC_COLLATE = 'en_US.utf8'
    LC_CTYPE = 'en_US.utf8'
    TEMPLATE = template0;
EOF

# 执行
docker exec -i documind-postgres psql -U postgres < init-db.sql
```

### 方式 3: 让 Spring Boot 自动创建

配置 `application-local.yml`：
```yaml
jpa:
  hibernate:
    ddl-auto: create-drop
```

启动后端时，Hibernate 会自动创建数据库（如果连接的是默认的 `postgres` 数据库，需要先手动创建 `documind`）。

## 备份与恢复

### 备份
```bash
docker exec documind-postgres pg_dump -U postgres documind > backup.sql
```

### 恢复
```bash
docker exec -i documind-postgres psql -U postgres documind < backup.sql
```

## 注意事项

1. **敏感信息**：`.env` 文件包含密码，禁止提交 Git
2. **端口冲突**：确保 `5432` 端口未被占用
3. **数据安全**：生产环境请修改默认密码
4. **手动创建数据库**：容器启动后需手动创建应用数据库
5. **pgvector 扩展**：镜像已预装，无需额外配置
