# DocuMind 数据库表结构文档

> 基于 `docs/database/schema_pg.sql` 生成，PostgreSQL 16 + pgvector。

## KB-05 / KB-06 任务协议变更

- 文档新增 `chunk_task_id`、`chunk_version`；分块日志主键同时作为任务 ID。
- 分块日志新增 `task_version`、`deadline`、`schedule_id`、`schedule_token`，状态支持 `pending/running/success/failed`。
- 日志新增有效任务截止时间索引。旧库执行 [迁移脚本](migrations/20261028_kb_task_versions.sql)，任务状态与升级步骤见 [任务流程](../knowledge-task-lifecycle.md)。

## KB-07 / KB-08 配置一致性变更

- `t_knowledge_base` 新增有效名称唯一索引 `uk_kb_active_name`，名称规范化后保存；原 Collection 全局唯一约束保持。
- 调度表没有新增字段；上传、编辑、启停在同一事务中同步已有调度字段，修改来源时清除旧基线并使旧租约失效。
- 已有库执行 [名称迁移](migrations/20261028_kb_names.sql)，先解决空白/重名；详细规则见 [配置与调度](../knowledge-config-and-schedule.md)。

## KB-10 / KB-11 刷新与文件回收变更

- 执行表新增 `lock_token`、`deadline`、`next_run_time`、`old_file_url`、`candidate_url`；下载前创建记录，覆盖整个刷新生命周期。
- 新增 `t_knowledge_file_cleanup` 保存上传前候选键、旧文件回收与失败重试信息；文件引用、索引、成功摘要和回收记录同事务发布。
- 已有库执行 [刷新迁移](migrations/20261028_kb_refresh_cleanup.sql)，流程、配置和边界见 [刷新与文件回收](../knowledge-refresh-and-cleanup.md)。

## KB-12 / KB-13 / KB-14 资源生命周期变更

- 知识库新增 `init_status`（ready/initializing/failed）、`init_error`、`next_init_time`，保留初始化失败的资源归属并允许幂等恢复。已有库默认 ready。
- 文件回收记录新增 `deadline`，用于首次上传尚在执行时暂缓清理；过期后可回收未被引用的对象。
- 文档日志按审计保留并结束在途状态；删除源文件复用持久清理记录。
- 执行 [资源生命周期迁移](migrations/20261028_kb_resource_lifecycle.sql)，详细流程见 [实现说明](../knowledge-resource-lifecycle.md)。

## KB-22 / KB-23 / KB-24 上传、权限与诊断

- 分块日志新增 `stage`（validate/extract/chunk/embed/persist），保存失败发生阶段；阶段检查点和失败诊断在短事务中写入。
- 诊断默认保留 90 天，只回收过期终态日志；资源归属记录和运行任务不随诊断清理删除。
- 执行 [阶段迁移](migrations/20261028_kb_diagnostic_stage.sql)，详细权限及配置见 [实现说明](../knowledge-upload-access-preview.md)。上传限流和权限不新增业务表。

---

## 目录

1. [用户与会话](#1-用户与会话)
2. [知识库](#2-知识库)
3. [摄取流水线（Ingestion Pipeline）](#3-摄取流水线)
4. [RAG 意图与查询](#4-rag-意图与查询)
5. [追踪溯源（Trace）](#5-追踪溯源trace)
6. [业务审计](#6-业务审计)

---

## 1. 用户与会话

### 关系图

```
t_user ──┬── t_conversation (1:N)
         └── t_message_feedback (1:N)

t_conversation ──┬── t_message               (1:N)
                 └── t_message_feedback      (1:N)
                 └── t_conversation_summary  (1:1)

t_message ──┬── t_message_feedback (1:1)
            └── t_conversation_summary (via last_message_id)
```

### t_user — 系统用户

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| username | VARCHAR(64) UNIQUE | 用户名 |
| password | VARCHAR(128) | 密码 |
| role | VARCHAR(32) | 角色：admin / user |
| avatar | VARCHAR(128) | 头像 |
| deleted | SMALLINT | 软删：0 正常 / 1 删除 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |

### t_conversation — 会话列表

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| conversation_id | VARCHAR(20) | 会话 ID |
| user_id | VARCHAR(20) FK → t_user | 所属用户 |
| title | VARCHAR(128) | 会话标题 |
| last_time | TIMESTAMP | 最近消息时间 |
| deleted | SMALLINT | 软删 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |

> 唯一约束：`(conversation_id, user_id)`

### t_conversation_summary — 会话摘要

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| conversation_id | VARCHAR(20) | 会话 ID |
| user_id | VARCHAR(20) | 用户 ID |
| last_message_id | VARCHAR(20) | 摘要截止的消息 ID |
| content | TEXT | 摘要内容 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |
| deleted | SMALLINT | 软删 |

> 与 t_conversation 一对一，用于上下文压缩。

### t_message — 会话消息

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| conversation_id | VARCHAR(20) | 会话 ID |
| user_id | VARCHAR(20) | 用户 ID |
| role | VARCHAR(16) | 角色：user / assistant |
| content | TEXT | 消息内容 |
| thinking_content | TEXT | 深度思考内容（可选） |
| thinking_duration | INTEGER | 深度思考耗时（秒） |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |
| deleted | SMALLINT | 软删 |

### t_message_feedback — 消息反馈

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| message_id | VARCHAR(20) FK → t_message | 消息 ID |
| conversation_id | VARCHAR(20) | 会话 ID |
| user_id | VARCHAR(20) | 用户 ID |
| vote | SMALLINT | 1 赞 / -1 踩 |
| reason | VARCHAR(255) | 反馈原因 |
| comment | VARCHAR(1024) | 反馈评论 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |
| deleted | SMALLINT | 软删 |

> 唯一约束：`(message_id, user_id)` — 每条消息每用户仅可评价一次

### t_sample_question — 示例问题

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| title | VARCHAR(64) | 展示标题 |
| description | VARCHAR(255) | 描述 |
| question | VARCHAR(255) | 问题内容 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |
| deleted | SMALLINT | 软删 |

---

## 2. 知识库

### 关系图

```
t_user ──┬── t_knowledge_base (created_by)

t_knowledge_base ──┬── t_knowledge_document             (1:N)
                   ├── t_knowledge_chunk               (1:N)
                   ├── t_knowledge_document_chunk_log   (1:N)
                   ├── t_knowledge_document_schedule     (1:N)
                   │   └── t_knowledge_document_schedule_exec (1:N)
                   └── t_knowledge_vector（通过 collection_name 关联）

t_knowledge_document ──┬── t_knowledge_chunk            (1:N)
                        ├── t_knowledge_document_chunk_log (1:1)
                        └── t_ingestion_task               (1:N)
```

### t_knowledge_base — 知识库

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| name | VARCHAR(128) | 知识库名称 |
| embedding_model | VARCHAR(64) | 嵌入模型标识 |
| collection_name | VARCHAR(64) UNIQUE | Collection 名称（Milvus/pgvector） |
| created_by / updated_by | VARCHAR(20) | 创建/修改人 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |
| deleted | SMALLINT | 软删 |

### t_knowledge_document — 知识库文档

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| kb_id | VARCHAR(20) FK → t_knowledge_base | 所属知识库 |
| doc_name | VARCHAR(256) | 文档名称 |
| file_url | VARCHAR(1024) | 文件存储路径 |
| file_type | VARCHAR(16) | 文件类型 |
| file_size | BIGINT | 文件大小（字节） |
| process_mode | VARCHAR(16) | 处理模式：chunk / pipeline |
| status | VARCHAR(16) | 状态：pending / running / success / failed |
| chunk_count | INTEGER | 分块数量 |
| chunk_strategy | VARCHAR(32) | 分块策略 |
| chunk_config | JSONB | 分块配置 |
| pipeline_id | VARCHAR(20) | 关联 Pipeline ID |
| source_type / source_location | VARCHAR | 来源类型与地址 |
| schedule_enabled / schedule_cron |  | 定时刷新配置 |
| enabled | SMALLINT | 是否启用 |
| created_by / updated_by | VARCHAR(20) | 创建/修改人 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |
| deleted | SMALLINT | 软删 |

### t_knowledge_chunk — 文档分块

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| kb_id | VARCHAR(20) | 知识库 ID |
| doc_id | VARCHAR(20) FK → t_knowledge_document | 文档 ID |
| chunk_index | INTEGER | 分块序号 |
| content | TEXT | 分块内容 |
| content_hash | VARCHAR(64) | 内容哈希（去重/变更检测） |
| char_count / token_count | INTEGER | 字符数 / Token 数 |
| enabled | SMALLINT | 是否启用 |
| created_by / updated_by | VARCHAR(20) | 创建/修改人 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |
| deleted | SMALLINT | 软删 |

### t_knowledge_document_chunk_log — 分块处理日志

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| doc_id | VARCHAR(20) | 文档 ID |
| status | VARCHAR(16) | 处理状态 |
| process_mode | VARCHAR(16) | 处理模式 |
| chunk_strategy | VARCHAR(16) | 分块策略 |
| pipeline_id | VARCHAR(20) | Pipeline ID |
| extract_duration / chunk_duration / embed_duration / persist_duration | BIGINT | 各阶段耗时（ms） |
| total_duration | BIGINT | 总耗时 |
| chunk_count | INTEGER | 分块数 |
| error_message | TEXT | 错误信息 |
| start_time / end_time | TIMESTAMP | 起止时间 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |

### t_knowledge_document_schedule — 文档定时刷新

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| doc_id | VARCHAR(20) UNIQUE | 文档 ID |
| kb_id | VARCHAR(20) | 知识库 ID |
| cron_expr | VARCHAR(64) | Cron 表达式 |
| enabled | SMALLINT | 是否启用 |
| next_run_time / last_run_time | TIMESTAMP | 下次/上次执行时间 |
| last_success_time | TIMESTAMP | 上次成功时间 |
| last_status / last_error | VARCHAR | 上次状态/错误 |
| last_etag / last_modified | VARCHAR | 用于变更检测 |
| last_content_hash | VARCHAR(128) | 内容哈希 |
| lock_owner / lock_until | VARCHAR / TIMESTAMP | 分布式锁 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |

### t_knowledge_document_schedule_exec — 定时刷新执行记录

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| schedule_id | VARCHAR(20) | 调度 ID |
| doc_id / kb_id | VARCHAR(20) | 文档/知识库 ID |
| status | VARCHAR(16) | 执行状态 |
| message | VARCHAR(512) | 消息 |
| start_time / end_time | TIMESTAMP | 起止时间 |
| file_name / file_size / content_hash |  | 本次文件信息 |
| etag / last_modified | VARCHAR | HTTP 缓存头 |
| lock_token | VARCHAR(128) | 本次执行的租约令牌 |
| deadline / next_run_time | TIMESTAMP | 全过程截止时间 / 执行开始时推算的下次时间 |
| old_file_url / candidate_url | VARCHAR(1024) | 旧对象键 / 上传前登记的候选对象键 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |

### t_knowledge_file_cleanup — 文件回收持久记录

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 回收记录 ID |
| doc_id | VARCHAR(20) | 所属文档 |
| file_url | VARCHAR(1024) UNIQUE | 对象键 |
| exec_id | VARCHAR(20) | 刷新候选关联执行；首次上传候选复用预分配 docId；旧文件为空 |
| deadline | TIMESTAMP | 首次上传截止时间；刷新候选沿用执行记录的截止时间 |
| state | VARCHAR(16) | staged / pending / deleting / deleted |
| attempts | INTEGER | 已领取清理次数 |
| next_attempt_time | TIMESTAMP | 下次执行时间；旧文件删除完成后为空 |
| last_error | TEXT | 最近删除异常或仍被引用原因 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |

### t_knowledge_vector — 向量存储（pgvector）

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键（= chunk_id） |
| collection_name | VARCHAR(64) | Collection 名称（= 知识库） |
| content | TEXT | 分块文本 |
| metadata | JSONB | 元数据（kb_id, doc_id 等） |
| embedding | vector(1536) | 向量（1536 维） |

> 索引：HNSW (余弦相似度) + metadata GIN

---

## 3. 摄取流水线（Ingestion Pipeline）

### 关系图

```
t_ingestion_pipeline ──┬── t_ingestion_pipeline_node (1:N)
                       └── t_ingestion_task          (1:N)

t_ingestion_task ──┬── t_ingestion_task_node (1:N)
                   └── t_knowledge_document   (1:N)
```

### t_ingestion_pipeline — 摄取流水线

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| name | VARCHAR(100) UNIQUE | 流水线名称 |
| description | TEXT | 描述 |
| created_by / updated_by | VARCHAR(20) | 创建/修改人 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |
| deleted | SMALLINT | 软删 |

### t_ingestion_pipeline_node — 流水线节点

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| pipeline_id | VARCHAR(20) FK → t_ingestion_pipeline | 所属流水线 |
| node_id | VARCHAR(20) | 节点标识（流水线内唯一） |
| node_type | VARCHAR(16) | 节点类型 |
| next_node_id | VARCHAR(20) | 下一节点（链式结构） |
| settings_json | JSONB | 节点配置 |
| condition_json | JSONB | 条件表达式 |
| created_by / updated_by | VARCHAR(20) | 创建/修改人 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |
| deleted | SMALLINT | 软删 |

> 唯一约束：`(pipeline_id, node_id, deleted)`

### t_ingestion_task — 摄取任务

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| pipeline_id | VARCHAR(20) | 使用的流水线 |
| source_type | VARCHAR(20) | 来源类型 |
| source_location | TEXT | 来源地址/URL |
| source_file_name | VARCHAR(255) | 原始文件名 |
| status | VARCHAR(16) | 任务状态 |
| chunk_count | INTEGER | 分块数 |
| error_message / logs_json |  | 错误信息与节点日志 |
| metadata_json | JSONB | 扩展元数据 |
| started_at / completed_at | TIMESTAMP | 起止时间 |
| created_by / updated_by | VARCHAR(20) | 创建/修改人 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |
| deleted | SMALLINT | 软删 |

### t_ingestion_task_node — 任务节点执行记录

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| task_id | VARCHAR(20) | 任务 ID |
| pipeline_id | VARCHAR(20) | 流水线 ID |
| node_id | VARCHAR(20) | 节点标识 |
| node_type | VARCHAR(16) | 节点类型 |
| node_order | INTEGER | 执行顺序 |
| status | VARCHAR(16) | 节点状态 |
| duration_ms | BIGINT | 执行耗时 |
| message / error_message | TEXT | 消息与错误 |
| output_json | TEXT | 节点输出（全量） |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |
| deleted | SMALLINT | 软删 |

---

## 4. RAG 意图与查询

### t_intent_node — 意图树节点

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| kb_id | VARCHAR(20) | 关联知识库（可选） |
| intent_code | VARCHAR(64) | 意图唯一标识 |
| name | VARCHAR(64) | 展示名称 |
| level | SMALLINT | 层级：0=DOMAIN / 1=CATEGORY / 2=TOPIC |
| parent_code | VARCHAR(64) | 父节点 intent_code（自关联） |
| description | VARCHAR(512) | 语义描述 |
| examples | TEXT | 示例问题 |
| collection_name | VARCHAR(128) | 关联 Collection |
| top_k | INTEGER | 检索 TopK |
| mcp_tool_id | VARCHAR(128) | MCP 工具 ID |
| kind | SMALLINT | 类型：0=RAG 知识库 / 1=SYSTEM 系统交互 |
| prompt_snippet / prompt_template | TEXT | 提示词片段/模板 |
| param_prompt_template | TEXT | 参数提取提示词（MCP 模式） |
| sort_order | INTEGER | 排序 |
| enabled | SMALLINT | 是否启用 |
| create_by / update_by | VARCHAR(20) | 创建/修改人 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |
| deleted | SMALLINT | 软删 |

### t_query_term_mapping — 查询词归一化

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| domain | VARCHAR(64) | 领域 |
| source_term | VARCHAR(128) | 源词 |
| target_term | VARCHAR(128) | 目标词 |
| match_type | SMALLINT | 匹配类型：1=精确 / 2=模糊 |
| priority | INTEGER | 优先级 |
| enabled | SMALLINT | 是否启用 |
| remark | VARCHAR(255) | 备注 |
| create_by / update_by | VARCHAR(20) | 创建/修改人 |
| create_time / update_time | TIMESTAMP | 创建/更新时间 |
| deleted | SMALLINT | 软删 |

---

## 5. 追踪溯源（Trace）

> 注：当前 schema_pg.sql 中未包含追踪溯源相关表，以下为预留设计。

### 预留表结构

| 表名 | 说明 | 状态 |
|------|------|------|
| t_rag_trace_run | Trace 运行记录 | 待实现 |
| t_rag_trace_node | Trace 节点记录 | 待实现 |

---

## 6. 业务审计

### t_biz_change_log — 业务变更审计

| 字段 | 类型 | 说明 |
|------|------|------|
| id | VARCHAR(20) PK | 主键 |
| biz_type | VARCHAR(64) | 业务对象类型 |
| biz_id | VARCHAR(64) | 业务对象主键 |
| operation_type | VARCHAR(32) | 操作类型 |
| action_desc | VARCHAR(512) | 操作描述 |
| before_snapshot / after_snapshot | JSONB | 变更前后快照 |
| change_diff | JSONB | 变更差异 |
| operator_id / operator_name / operator_role | VARCHAR | 操作人信息 |
| success | BOOLEAN | 是否成功 |
| error_message | TEXT | 错误信息 |
| class_name / method_name | VARCHAR | 触发类/方法 |
| ip / user_agent | VARCHAR | 来源信息 |
| create_time | TIMESTAMPTZ | 创建时间（UTC） |

> 索引：(biz_type, biz_id), (create_time), (operator_id)

---

## 汇总：全局关系总览

```
t_user
 ├── t_conversation ── t_message ── t_message_feedback
 │                       └── t_conversation_summary
 ├── t_knowledge_base ── t_knowledge_document ── t_knowledge_chunk
 │                         ├── t_knowledge_document_chunk_log
 │                         ├── t_knowledge_document_schedule
 │                         │   └── t_knowledge_document_schedule_exec
 │                         └── t_ingestion_task ── t_ingestion_task_node
 ├── t_intent_node（自关联 parent_code）
 ├── t_query_term_mapping
 └── t_biz_change_log（独立审计，关联任意业务对象）

t_knowledge_vector（通过 collection_name 关联 t_knowledge_base）
t_ingestion_pipeline ── t_ingestion_pipeline_node
t_sample_question（独立，全局示例问题）
```

---

## 技术栈

| 组件 | 版本/说明 |
|------|----------|
| PostgreSQL | 16+ |
| 扩展 | pgvector（向量存储） |
| 字符集 | UTF8 |
| 排序规则 | en_US.utf8 |
| 软删 | deleted 字段（SMALLINT，0=正常，1=删除） |
| 时间戳 | create_time / update_time（TIMESTAMP） |
| JSON 支持 | JSONB（高效存储与查询） |
| 向量维度 | 1536（OpenAI embedding） |

---

## 生成说明

- 文档基于 `docs/database/schema_pg.sql` 自动生成
- 包含 15 张表的完整结构定义
- 适用于 PostgreSQL 16 + pgvector 扩展
