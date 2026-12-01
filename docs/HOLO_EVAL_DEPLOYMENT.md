# DocuMind 混合部署与 A/B 评测端口映射说明（本机双后端 + `holo` 全套底座/前端/DocReader）

为充分利用 `holo`（4 GB 内存服务器）与本机（Mac）的各自优势，当前采用「**有状态底座 + 前端 + DocReader 全部放 `holo`，多版本后端 + 算力模型留本机**」的混合架构。

---

## 一、容器与服务分布

### 1. `holo` 服务器（`/home/ubuntu/documind-infra/`）
所有端口在 `holo` 上仅绑定 **`127.0.0.1`**（不暴露公网），通过 SSH 隧道与本机互通：

| 容器名 | 服务 | `holo` 监听端口 | 说明 |
|---|---|---|---|
| `documind-postgres` | PostgreSQL 16 + `pgvector` | `127.0.0.1:5432` | 双独立库：`documind_baseline`（V9）与 `documind_sag2`（V10） |
| `documind-redis` | Redis 7（密码 `123456`） | `127.0.0.1:6379` | `maxmemory=256mb` |
| `documind-rustfs` | RustFS (S3 对象存储) | `127.0.0.1:9000` / `9001` | 9000 为 S3 API，9001 为控制台 |
| `documind-rmq-namesrv` | RocketMQ NameServer | `127.0.0.1:9876` | JVM `-Xms128m -Xmx256m` |
| `documind-rmq-broker` | RocketMQ Broker | `127.0.0.1:10909, 10911, 10912` | `brokerIP1=host.docker.internal`，JVM `-Xms256m -Xmx384m` |
| `documind-docreader` | Python 文档解析 gRPC | `127.0.0.1:50051` | `DOCREADER_MAX_WORKERS=1`，`mem_limit: 1200m` |
| `documind-frontend` | Nginx 前端 | `127.0.0.1:3080` | `--network host`，`/api/` 反代至 `http://127.0.0.1:19090` |

### 2. 本机 Mac（仅保留后端容器与本地模型）
| 容器 / 进程 | 服务 | 本机端口 | 说明 |
|---|---|---|---|
| `documind-backend` | **`eval/baseline`** 后端 | `localhost:9090` | 连接 `holo` 的 `documind_baseline` 库 |
| `documind-backend-sag2` | **`feat/sag2-multihop`** 后端 | `localhost:9091` | 连接 `holo` 的 `documind_sag2` 库 |
| 本机 Ollama | Embedding 模型 | `127.0.0.1:11434` | `embeddinggemma:300m-bf16`（768 维） |
| 本机 LLM 网关 | Chat 模型 | `127.0.0.1:3425` | `workbuddy/deepseek-v4.1-flash`（Key: `magpie`） |

---

## 二、双向 SSH 端口映射表

### 1. 正向转发（`-L`：本机 → `holo`）
让本机双后端容器和本机浏览器/脚本访问 `holo` 上的底座、DocReader 与前端：

| 端口 | 映射 | 用途 |
|---|---|---|
| `5432` | `127.0.0.1:5432 -> holo:127.0.0.1:5432` | PostgreSQL (`documind_baseline` / `documind_sag2`) |
| `6379` | `127.0.0.1:6379 -> holo:127.0.0.1:6379` | Redis |
| `9000` | `127.0.0.1:9000 -> holo:127.0.0.1:9000` | RustFS S3 API |
| `9001` | `127.0.0.1:9001 -> holo:127.0.0.1:9001` | RustFS Web 控制台 |
| `9876` | `127.0.0.1:9876 -> holo:127.0.0.1:9876` | RocketMQ NameServer |
| `10909` | `127.0.0.1:10909 -> holo:127.0.0.1:10909` | RocketMQ Fast Remoting |
| `10911` | `127.0.0.1:10911 -> holo:127.0.0.1:10911` | RocketMQ Broker Remoting |
| `10912` | `127.0.0.1:10912 -> holo:127.0.0.1:10912` | RocketMQ HA |
| `50051` | `127.0.0.1:50051 -> holo:127.0.0.1:50051` | `holo` DocReader gRPC |
| `3080` | `127.0.0.1:3080 -> holo:127.0.0.1:3080` | `holo` Frontend 页面入口 |

### 2. 反向转发（`-R`：`holo` → 本机）
让 `holo` 上的 `documind-frontend` 把 `/api/` 请求代理回本机后端：

| 端口 | 映射 | 用途 |
|---|---|---|
| `19090` | `holo:127.0.0.1:19090 -> 本机:9090` | 本机 `eval/baseline` 后端 API（避开 `holo` 已被占用的 `9090`） |

---

## 三、常用运维与恢复命令

### 1. 恢复双向 SSH 隧道（休眠/重启后执行）
```bash
pkill -f "ssh .*5432:127.0.0.1:5432.*holo" >/dev/null 2>&1 || true
ssh -f -N \
  -o ExitOnForwardFailure=yes \
  -o ServerAliveInterval=30 \
  -o ServerAliveCountMax=3 \
  -L 5432:127.0.0.1:5432 \
  -L 6379:127.0.0.1:6379 \
  -L 9000:127.0.0.1:9000 \
  -L 9001:127.0.0.1:9001 \
  -L 9876:127.0.0.1:9876 \
  -L 10909:127.0.0.1:10909 \
  -L 10911:127.0.0.1:10911 \
  -L 10912:127.0.0.1:10912 \
  -L 50051:127.0.0.1:50051 \
  -L 3080:127.0.0.1:3080 \
  -R 19090:127.0.0.1:9090 \
  holo
```

### 2. 验证各端点探针
```bash
curl -s http://localhost:9090/api/documind/health/live   # eval/baseline (本机)
curl -s http://localhost:9091/api/documind/health/live   # feat/sag2-multihop (本机)
curl -s http://localhost:3080/api/documind/health/live   # 前端代理 (holo -> 本机:9090)
```
