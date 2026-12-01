# DocuMind 数据库表结构

---

## 1. 用户与认证

### `t_user` 系统用户表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 主键 ID |
| username | VARCHAR(64) | NOT NULL | | 用户名（唯一索引 `uk_user_username`） |
| password | VARCHAR(128) | NOT NULL | | 加密密码哈希 |
| role | VARCHAR(32) | NOT NULL | | 用户角色（admin / user） |
| avatar | VARCHAR(512) | | | 用户头像 URL |
| avatar_key | VARCHAR(256) | | | 服务端头像资源键 |
| preferences | JSONB | NOT NULL | '{"theme": "system", "pageSize": 10}'::jsonb | 用户界面偏好设置（主题、默认分页大小） |
| deleted | SMALLINT | NOT NULL | 0 | 软删状态：0 正常 / 1 删除 |
| create_time | TIMESTAMP | | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | | CURRENT_TIMESTAMP | 更新时间 |

### `t_user_avatar_asset` 用户头像资产登记表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| object_key | VARCHAR(256) | PK, NOT NULL | | 对象存储唯一文件键 |
| user_id | VARCHAR(20) | NOT NULL | | 所属用户 ID |
| public_url | VARCHAR(512) | NOT NULL | | 公开访问 URL |
| create_time | TIMESTAMPTZ | NOT NULL | now() | 创建时间 |

---

## 2. 会话与问答

### `t_conversation` 会话列表表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 主键 ID |
| conversation_id | VARCHAR(20) | NOT NULL | | 会话唯一标识 |
| user_id | VARCHAR(20) | NOT NULL | | 所属用户 ID |
| title | VARCHAR(128) | NOT NULL | | 会话标题 |
| last_time | TIMESTAMP | | | 最近消息时间 |
| deleted | SMALLINT | | 0 | 软删状态：0 正常 / 1 删除 |
| create_time | TIMESTAMP | | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | | CURRENT_TIMESTAMP | 更新时间 |

### `t_conversation_summary` 会话摘要表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 主键 ID |
| conversation_id | VARCHAR(20) | NOT NULL | | 关联会话 ID |
| user_id | VARCHAR(20) | NOT NULL | | 用户 ID |
| last_message_id | VARCHAR(20) | NOT NULL | | 摘要截止的消息 ID |
| last_task_id | VARCHAR(20) | | | 最近生成摘要的任务 ID |
| content | TEXT | NOT NULL | | 压缩后的会话摘要内容 |
| version | BIGINT | NOT NULL | 0 | 摘要版本号 |
| deleted | SMALLINT | | 0 | 软删状态：0 正常 / 1 删除 |
| create_time | TIMESTAMP | | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | | CURRENT_TIMESTAMP | 更新时间 |

### `t_message` 会话消息记录表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 消息主键 ID |
| conversation_id | VARCHAR(20) | NOT NULL | | 关联会话 ID |
| user_id | VARCHAR(20) | NOT NULL | | 发送人用户 ID |
| role | VARCHAR(16) | NOT NULL | | 角色：user / assistant |
| content | TEXT | NOT NULL | | 消息正文 |
| thinking_content | TEXT | | | 深度思考内容 |
| thinking_duration | INTEGER | | | 深度思考耗时（秒） |
| sources | JSONB | NOT NULL | '[]'::jsonb | 溯源引用来源列表 |
| deleted | SMALLINT | | 0 | 软删状态：0 正常 / 1 删除 |
| create_time | TIMESTAMP | | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | | CURRENT_TIMESTAMP | 更新时间 |

### `t_message_feedback` 消息反馈评价表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 主键 ID |
| message_id | VARCHAR(20) | NOT NULL | | 关联消息 ID |
| conversation_id | VARCHAR(20) | NOT NULL | | 关联会话 ID |
| user_id | VARCHAR(20) | NOT NULL | | 评价用户 ID |
| vote | SMALLINT | NOT NULL | | 评价类型：1 赞 / -1 踩 |
| reason | VARCHAR(255) | | | 反馈原因标签 |
| comment | VARCHAR(1024) | | | 详细反馈意见 |
| event_version | BIGINT | NOT NULL | 0 | 事件版本号（保证乱序消费时幂等） |
| deleted | SMALLINT | NOT NULL | 0 | 软删/取消状态：0 有效 / 1 取消 |
| create_time | TIMESTAMP | NOT NULL | | 创建时间 |
| update_time | TIMESTAMP | NOT NULL | | 更新时间 |

### `t_chat_task` 问答执行任务表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 任务主键 ID |
| user_id | VARCHAR(20) | NOT NULL | | 所属用户 ID |
| conversation_id | VARCHAR(20) | NOT NULL | | 关联会话 ID |
| request_id | VARCHAR(64) | NOT NULL | | 幂等请求 ID |
| request_fingerprint | VARCHAR(64) | NOT NULL | | 请求指纹 |
| kb_id | VARCHAR(20) | | | 目标知识库 ID |
| user_message_id | VARCHAR(20) | NOT NULL | | 用户提问消息 ID |
| assistant_message_id | VARCHAR(20) | NOT NULL | | 助手应答消息 ID |
| status | VARCHAR(16) | NOT NULL | | 状态：RUNNING / SUCCESS / FAILED / CANCELLED |
| error_code | VARCHAR(32) | | | 错误代码 |
| error_message | VARCHAR(255) | | | 错误描述 |
| deadline_at | TIMESTAMP | NOT NULL | | 任务超时截止时间 |
| finished_at | TIMESTAMP | | | 任务结束时间 |
| create_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 更新时间 |

---

## 3. 知识库与分块存储

### `t_knowledge_base` 知识库主表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 知识库 ID |
| name | VARCHAR(128) | NOT NULL | | 知识库名称 |
| embedding_model | VARCHAR(64) | NOT NULL | | 嵌入模型标识 |
| collection_name | VARCHAR(64) | NOT NULL | | 向量集合全局唯一标识 |
| init_status | VARCHAR(16) | NOT NULL | 'ready' | 初始化状态：ready / initializing / failed |
| init_error | TEXT | | | 初始化失败原因 |
| next_init_time | TIMESTAMP | | | 下次重试时间 |
| created_by | VARCHAR(20) | NOT NULL | | 创建人 ID |
| updated_by | VARCHAR(20) | | | 更新人 ID |
| deleted | SMALLINT | NOT NULL | 0 | 软删状态：0 正常 / 1 删除 |
| create_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 更新时间 |

### `t_knowledge_document` 知识库文档表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 文档 ID |
| kb_id | VARCHAR(20) | NOT NULL | | 所属知识库 ID |
| doc_name | VARCHAR(256) | NOT NULL | | 文档名称 |
| file_url | VARCHAR(1024) | NOT NULL | | 对象存储私有文件路径 |
| file_type | VARCHAR(64) | NOT NULL | | 文件扩展类型 |
| file_size | BIGINT | | | 文件大小（字节） |
| process_mode | VARCHAR(16) | | 'chunk' | 处理模式：chunk / pipeline |
| status | VARCHAR(16) | NOT NULL | 'pending' | 状态：pending / running / success / failed |
| chunk_count | INTEGER | | 0 | 已切分分块数 |
| chunk_strategy | VARCHAR(32) | | | 分块策略 |
| chunk_config | JSONB | | | 分块策略参数配置 |
| chunk_task_id | VARCHAR(20) | | | 最近分块任务 ID |
| chunk_version | BIGINT | NOT NULL | 0 | 分块/配置单调递增版本号 |
| source_type | VARCHAR(16) | | | 来源类型：file / url |
| source_location | VARCHAR(1024) | | | 外部来源地址 |
| schedule_enabled | SMALLINT | | | 是否启用定时刷新 |
| schedule_cron | VARCHAR(64) | | | 定时刷新 Cron 表达式 |
| pipeline_id | VARCHAR(20) | | | 关联流水线 ID |
| enabled | SMALLINT | NOT NULL | 1 | 启用状态：1 启用 / 0 禁用 |
| created_by | VARCHAR(20) | NOT NULL | | 创建人 ID |
| updated_by | VARCHAR(20) | | | 更新人 ID |
| deleted | SMALLINT | NOT NULL | 0 | 软删状态：0 正常 / 1 删除 |
| create_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 更新时间 |

### `t_knowledge_chunk` 文档分块表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 分块唯一 ID |
| kb_id | VARCHAR(20) | NOT NULL | | 所属知识库 ID |
| doc_id | VARCHAR(20) | NOT NULL | | 所属文档 ID |
| chunk_index | INTEGER | NOT NULL | | 分块序号 |
| content | TEXT | NOT NULL | | 分块纯文本正文 |
| content_hash | VARCHAR(64) | | | 正文哈希值 |
| char_count | INTEGER | | | 字符数量 |
| token_count | INTEGER | | | Token 数量 |
| enabled | SMALLINT | NOT NULL | 1 | 启用状态：1 启用 / 0 禁用 |
| created_by | VARCHAR(20) | NOT NULL | | 创建人 ID |
| updated_by | VARCHAR(20) | | | 更新人 ID |
| deleted | SMALLINT | NOT NULL | 0 | 软删状态：0 正常 / 1 删除 |
| create_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 更新时间 |

### `t_knowledge_vector` 向量存储表（pgvector）
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 分块 ID |
| collection_name | VARCHAR(64) | NOT NULL | | 知识库所属 Collection |
| content | TEXT | | | 分块文本内容副本 |
| metadata | JSONB | | | 扩展元数据（含 doc_id, kb_id 等） |
| embedding | VECTOR(768) | | | 768 维文本嵌入向量（配置 HNSW 索引） |

### `t_knowledge_document_chunk_log` 分块处理任务日志表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 任务日志 ID |
| doc_id | VARCHAR(20) | NOT NULL | | 关联文档 ID |
| status | VARCHAR(16) | NOT NULL | | 状态：pending / running / success / failed |
| stage | VARCHAR(16) | | | 阶段：validate / extract / chunk / embed / persist |
| task_version | BIGINT | | | 提交时获取的文档版本 |
| deadline | TIMESTAMP | | | 任务截止超时时间 |
| process_mode | VARCHAR(16) | | | 处理模式 |
| chunk_strategy | VARCHAR(16) | | | 分块策略 |
| pipeline_id | VARCHAR(20) | | | 关联流水线 ID |
| schedule_id | VARCHAR(20) | | | 关联调度任务 ID |
| schedule_token | VARCHAR(128) | | | 关联租约令牌 |
| chunk_count | INTEGER | | | 生成分块数量 |
| extract_duration | BIGINT | | | 文本提取耗时（毫秒） |
| chunk_duration | bigint | | | 语义分块耗时（毫秒） |
| embed_duration | BIGINT | | | 向量化耗时（毫秒） |
| persist_duration | BIGINT | | | 数据库落库耗时（毫秒） |
| total_duration | BIGINT | | | 总体耗时（毫秒） |
| error_message | TEXT | | | 错误信息 |
| start_time | TIMESTAMP | | | 开始时间 |
| end_time | TIMESTAMP | | | 结束时间 |
| create_time | TIMESTAMP | | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | | CURRENT_TIMESTAMP | 更新时间 |

### `t_knowledge_document_schedule` 文档定时刷新配置表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 调度 ID |
| doc_id | VARCHAR(20) | NOT NULL | | 关联文档 ID（唯一） |
| kb_id | VARCHAR(20) | NOT NULL | | 关联知识库 ID |
| cron_expr | VARCHAR(64) | | | Cron 表达式 |
| enabled | SMALLINT | | 0 | 启用状态：1 启用 / 0 停用 |
| lock_owner | VARCHAR(128) | | | 租约持有节点 |
| lock_until | TIMESTAMP | | | 租约到期时间 |
| next_run_time | TIMESTAMP | | | 下次预期执行时间 |
| last_run_time | TIMESTAMP | | | 上次执行时间 |
| last_success_time | TIMESTAMP | | | 上次成功刷新时间 |
| last_status | VARCHAR(16) | | | 上次执行状态 |
| last_error | VARCHAR(512) | | | 上次错误信息 |
| last_etag | VARCHAR(256) | | | HTTP ETag 缓存头 |
| last_modified | VARCHAR(256) | | | HTTP Last-Modified 缓存头 |
| last_content_hash | VARCHAR(128) | | | 上次内容哈希 |
| create_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 更新时间 |

### `t_knowledge_document_schedule_exec` 定时刷新执行流水表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 执行流水 ID |
| schedule_id | VARCHAR(20) | NOT NULL | | 所属调度 ID |
| doc_id | VARCHAR(20) | NOT NULL | | 关联文档 ID |
| kb_id | VARCHAR(20) | NOT NULL | | 关联知识库 ID |
| status | VARCHAR(16) | NOT NULL | | 执行状态 |
| message | VARCHAR(512) | | | 执行反馈信息 |
| lock_token | VARCHAR(128) | | | 本次执行锁令牌 |
| deadline | TIMESTAMP | | | 本次全过程截止时间 |
| next_run_time | TIMESTAMP | | | 预估下次时间 |
| old_file_url | VARCHAR(1024) | | | 原文件路径 |
| candidate_url | VARCHAR(1024) | | | 候选新文件暂存路径 |
| file_name | VARCHAR(512) | | | 文件名称 |
| file_size | BIGINT | | | 文件大小（字节） |
| content_hash | VARCHAR(128) | | | 文件内容哈希 |
| etag | VARCHAR(256) | | | 响应 ETag |
| last_modified | VARCHAR(256) | | | 响应 Last-Modified |
| start_time | TIMESTAMP | | | 开始时间 |
| end_time | TIMESTAMP | | | 结束时间 |
| create_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 更新时间 |

### `t_knowledge_file_cleanup` 孤儿与过期文件回收表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 清理记录 ID |
| doc_id | VARCHAR(20) | NOT NULL | | 关联文档 ID |
| file_url | VARCHAR(1024) | NOT NULL | | 待清理对象文件路径（唯一键） |
| exec_id | VARCHAR(20) | | | 关联刷新执行 ID |
| deadline | TIMESTAMP | | | 首次上传保护截止时间 |
| state | VARCHAR(16) | NOT NULL | 'staged' | 清理状态：staged / pending / deleting / deleted |
| attempts | INTEGER | NOT NULL | 0 | 已尝试清理次数 |
| next_attempt_time | TIMESTAMP | | | 下次重试时间 |
| last_error | TEXT | | | 最近清理失败原因 |
| create_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 更新时间 |

---

## 4. 意图与检索配置

### `t_intent_node` 意图树节点表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 节点 ID |
| intent_code | VARCHAR(64) | NOT NULL | | 业务唯一标识（唯一索引 `uk_intent_code_active`） |
| name | VARCHAR(64) | NOT NULL | | 意图展示名称 |
| level | SMALLINT | NOT NULL | | 层级：0 DOMAIN / 1 CATEGORY / 2 TOPIC |
| parent_code | VARCHAR(64) | | | 父意图标识（自关联） |
| kb_id | VARCHAR(20) | | | 默认关联知识库 ID |
| collection_name | VARCHAR(128) | | | 单库兼容字段 |
| collection_names | JSONB | NOT NULL | '[]'::jsonb | 关联知识库 Collection 标识列表 |
| top_k | INTEGER | | | 意图指定检索 TopK |
| kind | SMALLINT | NOT NULL | 0 | 类型：0 RAG 知识库检索 / 1 SYSTEM 系统交互直答 |
| prompt_snippet | TEXT | | | 提示词注入片段 |
| prompt_template | TEXT | | | 提示词模版 |
| param_prompt_template | TEXT | | | 参数提取提示词模板 |
| mcp_tool_id | VARCHAR(128) | | | 关联 MCP 工具 ID |
| description | VARCHAR(512) | | | 意图语义描述 |
| examples | TEXT | | | 示例问句集 |
| require_confirm | SMALLINT | NOT NULL | 0 | 是否需要用户确认 |
| sort_order | INTEGER | NOT NULL | 0 | 排序权重 |
| enabled | SMALLINT | NOT NULL | 1 | 启用状态：1 启用 / 0 停用 |
| create_by | VARCHAR(20) | | | 创建人 ID |
| update_by | VARCHAR(20) | | | 修改人 ID |
| create_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 更新时间 |
| deleted | SMALLINT | NOT NULL | 0 | 软删状态：0 正常 / 1 删除 |

### `t_sample_question` 示例问题表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 主键 ID |
| title | VARCHAR(64) | | | 展示简题 |
| description | VARCHAR(255) | | | 补充描述 |
| question | VARCHAR(255) | NOT NULL | | 完整提问问题文本 |
| deleted | SMALLINT | | 0 | 软删状态：0 正常 / 1 删除 |
| create_time | TIMESTAMP | | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | | CURRENT_TIMESTAMP | 更新时间 |

### `t_query_term_mapping` 查询词归一化映射表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 映射 ID |
| domain | VARCHAR(64) | | | 业务领域分类 |
| source_term | VARCHAR(128) | NOT NULL | | 原始搜索词 |
| target_term | VARCHAR(128) | NOT NULL | | 归一化目标词 |
| match_type | SMALLINT | NOT NULL | 1 | 匹配方式：1 精确匹配 / 2 模糊匹配 |
| priority | INTEGER | NOT NULL | 100 | 替换优先级 |
| remark | VARCHAR(255) | | | 备注说明 |
| enabled | SMALLINT | NOT NULL | 1 | 启用状态：1 启用 / 0 停用 |
| create_by | VARCHAR(20) | | | 创建人 ID |
| update_by | VARCHAR(20) | | | 修改人 ID |
| deleted | SMALLINT | NOT NULL | 0 | 软删状态：0 正常 / 1 删除 |
| create_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 更新时间 |

---

## 5. 业务审计与链路追踪

### `t_biz_change_log` 业务变更审计日志表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 审计主键 ID |
| biz_type | VARCHAR(64) | NOT NULL | | 业务对象类型 |
| biz_id | VARCHAR(64) | NOT NULL | | 业务对象主键 |
| operation_type | VARCHAR(32) | NOT NULL | | 操作类型（CREATE / UPDATE / DELETE 等） |
| action_desc | VARCHAR(512) | | | 操作行为描述 |
| before_snapshot | JSONB | | | 变更前脱敏快照 |
| after_snapshot | JSONB | | | 变更后脱敏快照 |
| change_diff | JSONB | | | 属性字段级 Diff 差异 |
| operator_id | VARCHAR(64) | | | 操作人账号 ID |
| operator_name | VARCHAR(128) | | | 操作人显示名 |
| operator_role | VARCHAR(64) | | | 操作人角色 |
| success | BOOLEAN | NOT NULL | true | 是否操作成功 |
| error_message | TEXT | | | 失败错误原因 |
| class_name | VARCHAR(255) | | | 触发 Java 类名 |
| method_name | VARCHAR(255) | | | 触发方法名 |
| ip | VARCHAR(64) | | | 来源 IP 地址 |
| user_agent | VARCHAR(512) | | | 客户端 User-Agent |
| create_time | TIMESTAMPTZ | NOT NULL | now() | 创建时间（UTC） |

### `t_rag_trace_run` 链路追踪主运行表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 记录 ID |
| trace_id | VARCHAR(64) | NOT NULL | | 全局分布式链路 Trace ID |
| trace_name | VARCHAR(128) | | | 链路标识名称 |
| entry_method | VARCHAR(256) | | | 入口方法签名 |
| conversation_id | VARCHAR(20) | | | 关联会话 ID |
| task_id | VARCHAR(20) | | | 关联问答任务 ID |
| user_id | VARCHAR(20) | | | 关联用户 ID |
| status | VARCHAR(16) | NOT NULL | 'RUNNING' | 状态：RUNNING / SUCCESS / ERROR |
| error_message | VARCHAR(1000) | | | 异常错误信息 |
| start_time | TIMESTAMP(3) | | | 链路开始时间 |
| end_time | TIMESTAMP(3) | | | 链路结束时间 |
| duration_ms | BIGINT | | | 整体耗时（毫秒） |
| extra_data | TEXT | | | 扩展指标数据（JSON） |
| deleted | SMALLINT | | 0 | 软删状态 |
| create_time | TIMESTAMP | | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | | CURRENT_TIMESTAMP | 更新时间 |

### `t_rag_trace_node` 链路追踪节点记录表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 节点记录 ID |
| trace_id | VARCHAR(20) | NOT NULL | | 所属全局 Trace ID |
| node_id | VARCHAR(20) | NOT NULL | | 阶段节点唯一标识 |
| parent_node_id | VARCHAR(20) | | | 父节点 ID |
| depth | INTEGER | | 0 | 节点调用深度 |
| node_type | VARCHAR(16) | | | 节点类型 |
| node_name | VARCHAR(128) | | | 阶段节点名称 |
| class_name | VARCHAR(256) | | | 执行类名 |
| method_name | VARCHAR(128) | | | 执行方法名 |
| status | VARCHAR(16) | NOT NULL | 'RUNNING' | 节点状态：RUNNING / SUCCESS / ERROR |
| error_message | VARCHAR(1000) | | | 节点异常信息 |
| start_time | TIMESTAMP(3) | | | 节点开始时间 |
| end_time | TIMESTAMP(3) | | | 节点完成时间 |
| duration_ms | BIGINT | | | 阶段耗时（毫秒） |
| extra_data | TEXT | | | 节点出入参详情（JSON） |
| deleted | SMALLINT | | 0 | 软删状态 |
| create_time | TIMESTAMP | | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | | CURRENT_TIMESTAMP | 更新时间 |

---

## 6. 知识库数据源

- `t_knowledge_data_source` 保存知识库、接入类型、来源地址、同步间隔及下次运行时间。
- `t_knowledge_data_source_run` 保存同步状态、统计和失败摘要。同一数据源最多有一个排队或运行中的任务。
- `t_knowledge_document.data_source_id` 标记导入来源。同一数据源中的有效文档按 URL 去重。删除数据源会解除关联并保留文档。

### 历史入库流水线表

### `t_ingestion_pipeline` 摄取流水线配置表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 流水线 ID |
| name | VARCHAR(100) | NOT NULL | | 流水线唯一名称 |
| description | TEXT | | | 流水线业务描述 |
| created_by | VARCHAR(20) | | '' | 创建人 |
| updated_by | VARCHAR(20) | | '' | 更新人 |
| deleted | SMALLINT | NOT NULL | 0 | 软删状态：0 正常 / 1 删除 |
| create_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 更新时间 |

### `t_ingestion_pipeline_node` 摄取流水线节点定义表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 节点主键 ID |
| pipeline_id | VARCHAR(20) | NOT NULL | | 所属流水线 ID |
| node_id | VARCHAR(20) | NOT NULL | | 流水线内唯一节点标识 |
| node_type | VARCHAR(16) | NOT NULL | | 节点类型 |
| next_node_id | VARCHAR(20) | | | 下一处理节点 ID |
| settings_json | JSONB | | | 节点运行参数配置 |
| condition_json | JSONB | | | 节点流转条件表达式 |
| created_by | VARCHAR(20) | | '' | 创建人 |
| updated_by | VARCHAR(20) | | '' | 更新人 |
| deleted | SMALLINT | NOT NULL | 0 | 软删状态：0 正常 / 1 删除 |
| create_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 更新时间 |

### `t_ingestion_task` 摄取任务调度实例表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 任务实例 ID |
| pipeline_id | VARCHAR(20) | NOT NULL | | 绑定流水线 ID |
| source_type | VARCHAR(20) | NOT NULL | | 数据来源类型 |
| source_location | TEXT | | | 来源地址或远程 URL |
| source_file_name | VARCHAR(255) | | | 原始数据文件名 |
| status | VARCHAR(16) | NOT NULL | | 状态：PENDING / RUNNING / SUCCESS / FAILED |
| chunk_count | INTEGER | | 0 | 摄取分块总数 |
| error_message | TEXT | | | 失败错误原因 |
| logs_json | JSONB | | | 执行日志详情集合 |
| metadata_json | JSONB | | | 任务扩展元数据 |
| started_at | TIMESTAMP | | | 启动时间 |
| completed_at | TIMESTAMP | | | 完成时间 |
| created_by | VARCHAR(20) | | '' | 创建人 |
| updated_by | VARCHAR(20) | | '' | 更新人 |
| deleted | SMALLINT | NOT NULL | 0 | 软删状态：0 正常 / 1 删除 |
| create_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 更新时间 |

### `t_ingestion_task_node` 摄取任务节点执行记录表
| 字段 | 类型 | 约束 | 默认值 | 说明 |
|---|---|---|---|---|
| id | VARCHAR(20) | PK, NOT NULL | | 节点执行记录 ID |
| task_id | VARCHAR(20) | NOT NULL | | 所属摄取任务 ID |
| pipeline_id | VARCHAR(20) | NOT NULL | | 所属流水线 ID |
| node_id | VARCHAR(20) | NOT NULL | | 节点业务标识 |
| node_type | VARCHAR(16) | NOT NULL | | 节点类型 |
| node_order | INTEGER | NOT NULL | 0 | 节点拓扑执行序号 |
| status | VARCHAR(16) | NOT NULL | | 状态：RUNNING / SUCCESS / FAILED |
| duration_ms | BIGINT | NOT NULL | 0 | 节点执行耗时（毫秒） |
| message | TEXT | | | 节点常规输出消息 |
| error_message | TEXT | | | 节点执行错误信息 |
| output_json | TEXT | | | 节点输出全量数据快照 |
| deleted | SMALLINT | NOT NULL | 0 | 软删状态：0 正常 / 1 删除 |
| create_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 创建时间 |
| update_time | TIMESTAMP | NOT NULL | CURRENT_TIMESTAMP | 更新时间 |
