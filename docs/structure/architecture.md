# DocuMind 后端模块架构

> 本结构参考 ragent 项目的六层架构（内核 → 能力 → 业务域 → 对话域 → 管理域 → 装配）重组。
> 模块统一使用 `documind-` 前缀，包根 `com.documind`。
> 状态说明：✅ 已实现　⏳ 待定（暂未创建模块，仅预留规划）。

## 六层总览

```
documind
├── L0  documind-L0-foundation        通用地基 ✅
│
├── L1  documind-L1-ai-engine         模型引擎 ⏳
├── L1  documind-L1-repository        数据仓储 ✅
├── L1  documind-L1-doc               文档引擎 ⏳
├── L1  documind-L1-audit             审计日志 ⏳
├── L1  documind-L1-identity          账号身份 ✅
├── L1  documind-L1-mcp               工具集成 ⏳
│
├── L2  documind-L2-kb                知识库 ⏳
├── L2  documind-L2-ingest            摄取流水线 ⏳
│
├── L3  documind-L3-chat              对话问答 ⏳
│
├── L4  documind-L4-console           管理看板 ⏳
│
└── L5  documind-L5-app               启动装配 ✅
```

**依赖铁律**：只允许向下依赖，禁止向上依赖、禁止平级循环。

## 模块清单

### L0 · 通用地基

| 模块 | 状态 | 职责 | 关键内容 |
|---|---|---|---|
| `documind-L0-foundation` | ✅ | 跨模块共享的技术地基 | `foundation.dto.Result/Results`、异常体系（`ClientException/ServiceException/GlobalExceptionHandler`）、`foundation.context.UserContext/LoginUser`、`foundation.config.DataBaseConfig`（MyBatis-Plus 分页 + 字段自动填充）、`foundation.errorcode`、`foundation.constants`、`foundation.database.MyMetaObjectHandler` |

> 注：审计相关常量（`BizChangeBizType`、`BizChangeOperationType`、`BizChangeLogContext`）暂驻 `foundation.constants`，待 `documind-L1-audit` 实现后迁入。

### L1 · 能力层（只依赖 foundation）

| 模块 | 状态 | 职责 | 关键内容 |
|---|---|---|---|
| `documind-L1-ai-engine` | ⏳ | 模型引擎 | model（模型调度/降级/能力声明）、chat、embedding、rerank、token、image、vlm、http、config、enums |
| `documind-L1-repository` | ✅ | 数据仓储 | vector：VectorStoreService/Admin、VectorSpaceId/Spec、Milvus/PgVector 实现、Graph/Keyword 同步包装；storage：FileStorageService、StoredFileDTO、RemoteFileFetcher。数据平面抽象，不感知业务域 |
| `documind-L1-doc` | ⏳ | 文档引擎 | parser（DocumentParser/Selector、Tika/MinerU/POI/Excel/Csv/Markdown/Image）；chunk（ChunkingMode/Strategy/Options、block-aware 分块、VectorChunk、ChunkEmbeddingService） |
| `documind-L1-audit` | ⏳ | 审计日志 | `@LogRecord` 注解基建、BizChangeLogContext、BizChangeBizType/OperationType、BizChangeLogController/Service、BizChangeLogDO/Mapper |
| `documind-L1-identity` | ✅ | 账号身份 | `identity.controller.AuthController`（登录/登出）+ `UserController`（用户管理）、`identity.service.AuthService/UserService`、`identity.config`（SaToken 配置 + `SaTokenStpInterfaceImpl` 角色提供）、`identity.interceptor.UserContextInterceptor`（填充 UserContext）、`identity.dao`（UserDO/UserMapper）、`identity.enums.UserRole` |
| `documind-L1-mcp` | ⏳ | 工具集成 | MCP 工具注册、executor 工具执行器、config |

### L2 · 业务域（只依赖 foundation + 能力层）

| 模块 | 状态 | 职责 | 关键内容 |
|---|---|---|---|
| `documind-L2-kb` | ⏳ | 知识库 | KnowledgeBase/Chunk/Document 的 Controller+Service+impl、MQ 消费者（文档分块/知识库清理 + 事务消息）、定时刷新 + 分布式锁、上传限流 Filter、enums、dao |
| `documind-L2-ingest` | ⏳ | 摄取流水线 | IngestionEngine、PipelineDefinition/Node、Pipeline/Task Controller、strategy、service、dao |

### L3 · 对话域（只依赖 foundation + 能力层 + 业务域）

| 模块 | 状态 | 职责 | 关键内容 |
|---|---|---|---|
| `documind-L3-chat` | ⏳ | 对话问答 | RAGChat/Conversation/Graph/IntentTree/MessageFeedback/QueryTermMapping/RAGSettings/RagTrace/SampleQuestion Controller；retrieval 多通道检索、intent 意图树、prompt 拼接、trace、eval、mq、dao |

### L4 · 管理域（只依赖 foundation + 能力层 + 业务域）

| 模块 | 状态 | 职责 | 关键内容 |
|---|---|---|---|
| `documind-L4-console` | ✅ | 管理看板 | ConsoleSettingsController + DashboardController + vo + DashboardService/impl（统计聚合与全局配置） |

### L5 · 装配（只依赖所有下层模块）

| 模块 | 状态 | 职责 | 关键内容 |
|---|---|---|---|
| `documind-L5-app` | ✅ | 启动装配 | `com.documind.app.DocumindApplication`：仅 `@SpringBootApplication(scanBasePackages="com.documind")` + `@MapperScan("com.documind.identity.dao.mapper")` + 全局配置，不承载业务代码 |

## 依赖关系（当前实现部分）

```
documind-L5-app ──→ documind-L4-console ──→ documind-L2-kb ──→ documind-L1-repository ──→ documind-L0-foundation
        │                                         │                    │
        │                                         └────────────────────┴─────────────→ documind-L0-foundation
        └──→ documind-L1-identity ───────────────────────────────────────────────────→ documind-L0-foundation
```

## 当前实现状态汇总

- ✅ 已实现：`documind-L0-foundation`、`documind-L1-repository`、`documind-L1-identity`、`documind-L2-kb`、`documind-L4-console`、`documind-L5-app`（以及 `documind-L1-doc`）
- ⏳ 待定：`documind-L1-ai-engine`、`documind-L1-audit`、`documind-L1-mcp`、`documind-L2-ingest`、`documind-L3-chat`
