# 独立 PostgreSQL 测试实例

日常部署使用 [deploy](../../deploy/README.md) 下的配置，已有数据在 `5433/documind_bench1000`。本目录用于单独创建隔离实例，端口为 5432。

独立实例使用 PostgreSQL 16 + pgvector，Compose 为 [docker-compose.yml](docker-compose.yml)。以下命令均在仓库根目录执行。

## 启动与连接

```bash
docker compose -f docker/postgres/docker-compose.yml up -d
```

```bash
docker exec documind-postgres pg_isready -U postgres
```

默认连接 `jdbc:postgresql://localhost:5432/documind`，开发用户名/密码默认 `postgres`，实际值以私有配置为准。不要将开发密码用于生产环境。

Compose 不指定应用数据库名；**仅全新环境且目标库不存在时**创建一次：

```bash
docker exec documind-postgres createdb -U postgres documind
```

镜像提供 pgvector 扩展文件；每个数据库仍须启用 `vector`。业务结构由应用 Flyway 管理，不使用 JPA / Hibernate 自动建表或 `create-drop`。全新库可通过 `docs/database/schema_pg.sql` 初始化。已有数据库升级遵循 Flyway 版本化迁移。

## 停止与持久化

```bash
docker compose -f docker/postgres/docker-compose.yml stop
```

业务数据保存在 Compose 卷 `postgres_data` 中（本机实际名称通常为 `postgres_postgres_data`）。`stop` 保留容器和数据，普通 `down` 移除容器/网络但保留命名卷。

**禁止把 `down --volumes` 当作保留数据的停止方式：它会删除数据库卷。** 清理测试资源时须核对所属项目，不能删除业务库或其它项目卷。

## 备份与恢复

备份此独立实例时显式指定配置。省略 `--config` 时默认备份 `deploy/backup.json` 中的测评库。

```bash
python3 -I scripts/backup.py --config docker/backup/config.example.json backup
```

工具校验 pg_dump 归档并记录 manifest；在线备份只包含数据库，不包含对象文件。恢复默认写入新的隔离目标，拒绝静默覆盖业务库。全量 DDL 结构见 [schema_pg.sql](../../docs/database/schema_pg.sql)。
