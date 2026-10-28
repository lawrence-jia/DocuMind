-- 由知识库定向集成测试在随机 kb01_* / kb1011_* schema 中加载，不用于部署。
-- 基于 docs/database/schema_pg.sql 提取知识库所需的八张表；保留真实主键、非空约束和逻辑删除字段。
-- 模型替身返回 3 维向量，所以只将测试表 embedding 改为 vector(3)，生产 schema 仍是 1536 维。
-- 故障注入的 CHECK 约束及 DELETE 触发器由测试 setup() 添加，不写入业务 schema。
-- 不添加专门的 chunk_index 唯一约束，以验证 Service 文档行锁本身对人工并发分配序号的保护。
-- Collection 和模型是生成向量的上下文，事务复查时还会重新读取并锁定此记录。
CREATE TABLE t_knowledge_base (
    init_status VARCHAR(16) NOT NULL DEFAULT 'ready',
    init_error TEXT,
    next_init_time TIMESTAMP,
    id              VARCHAR(20)       NOT NULL PRIMARY KEY,
    name            VARCHAR(128) NOT NULL,
    embedding_model VARCHAR(64)  NOT NULL,
    collection_name VARCHAR(64) NOT NULL,
    created_by      VARCHAR(20)  NOT NULL,
    updated_by      VARCHAR(20),
    create_time     TIMESTAMP  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time     TIMESTAMP  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted         SMALLINT     NOT NULL DEFAULT 0,
    CONSTRAINT uk_collection_name UNIQUE (collection_name)
);
CREATE INDEX idx_kb_init_due ON t_knowledge_base(next_init_time) WHERE deleted=0 AND init_status IN ('initializing','failed');
CREATE UNIQUE INDEX uk_kb_active_name ON t_knowledge_base ((btrim(regexp_replace(name, '[[:space:]]+', ' ', 'g')))) WHERE deleted = 0;

-- chunk_count 与新增/删除分块同事务维护；行锁作为人工维护路径的文档级协调点。
CREATE TABLE t_knowledge_document (
    id               VARCHAR(20)        NOT NULL PRIMARY KEY,
    kb_id            VARCHAR(20)        NOT NULL,
    doc_name         VARCHAR(256)  NOT NULL,
    enabled          SMALLINT      NOT NULL DEFAULT 1,
    chunk_count      INTEGER       DEFAULT 0,
    chunk_task_id    VARCHAR(20),
    chunk_version    BIGINT        NOT NULL DEFAULT 0,
    file_url         VARCHAR(1024) NOT NULL,
    file_type        VARCHAR(64)   NOT NULL,
    file_size        BIGINT,
    process_mode     VARCHAR(16)   DEFAULT 'chunk',
    status           VARCHAR(16)   NOT NULL DEFAULT 'pending',
    source_type      VARCHAR(16),
    source_location  VARCHAR(1024),
    schedule_enabled SMALLINT,
    schedule_cron    VARCHAR(64),
    chunk_strategy   VARCHAR(32),
    chunk_config     JSONB,
    pipeline_id      VARCHAR(20),
    created_by       VARCHAR(20)   NOT NULL,
    updated_by       VARCHAR(20),
    create_time      TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time      TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted          SMALLINT      NOT NULL DEFAULT 0
);

-- 正文与管理状态的主记录；@TableLogic 使用 deleted 过滤有效块。
CREATE TABLE t_knowledge_chunk (
    id           VARCHAR(20)      NOT NULL PRIMARY KEY,
    kb_id        VARCHAR(20)      NOT NULL,
    doc_id       VARCHAR(20)      NOT NULL,
    chunk_index  INTEGER     NOT NULL,
    content      TEXT        NOT NULL,
    content_hash VARCHAR(64),
    char_count   INTEGER,
    token_count  INTEGER,
    enabled      SMALLINT    NOT NULL DEFAULT 1,
    created_by   VARCHAR(20) NOT NULL,
    updated_by   VARCHAR(20),
    create_time  TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time  TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted      SMALLINT    NOT NULL DEFAULT 0
);

-- 与正文表沿用相同的 id；JSONB 中的 doc_id 以及 collection_name 用来检查索引归属。
CREATE TABLE t_knowledge_vector (
    id              VARCHAR(20) PRIMARY KEY,
    collection_name VARCHAR(64) NOT NULL,
    content         TEXT,
    metadata        JSONB,
    embedding       vector(3)
);


-- 文档重建的成功日志与数据同事务发布，失败日志在事务回滚后记录。
CREATE TABLE t_knowledge_document_chunk_log (
    stage VARCHAR(16),
    task_version BIGINT,
    deadline TIMESTAMP,
    schedule_id VARCHAR(20),
    schedule_token VARCHAR(128),
    id VARCHAR(20) PRIMARY KEY,
    doc_id VARCHAR(20), status VARCHAR(16), process_mode VARCHAR(16),
    chunk_strategy VARCHAR(32), pipeline_id VARCHAR(20),
    extract_duration BIGINT, chunk_duration BIGINT, embed_duration BIGINT,
    persist_duration BIGINT, total_duration BIGINT, chunk_count INTEGER,
    error_message TEXT, start_time TIMESTAMP, end_time TIMESTAMP,
    create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_chunk_task_deadline ON t_knowledge_document_chunk_log(deadline) WHERE status IN ('pending','running');

CREATE TABLE t_knowledge_document_schedule (
    id                VARCHAR(20)       NOT NULL PRIMARY KEY,
    doc_id            VARCHAR(20)       NOT NULL,
    kb_id             VARCHAR(20)       NOT NULL,
    cron_expr         VARCHAR(64),
    enabled           SMALLINT     DEFAULT 0,
    next_run_time     TIMESTAMP,
    last_run_time     TIMESTAMP,
    last_success_time TIMESTAMP,
    last_status       VARCHAR(16),
    last_error        VARCHAR(512),
    last_etag         VARCHAR(256),
    last_modified     VARCHAR(256),
    last_content_hash VARCHAR(128),
    lock_owner        VARCHAR(128),
    lock_until        TIMESTAMP,
    create_time       TIMESTAMP  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time       TIMESTAMP  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_doc_id UNIQUE (doc_id)
);
CREATE INDEX idx_next_run ON t_knowledge_document_schedule (next_run_time);
CREATE INDEX idx_lock_until ON t_knowledge_document_schedule (lock_until);
COMMENT ON TABLE t_knowledge_document_schedule IS '知识库文档定时刷新任务表';


CREATE TABLE t_knowledge_document_schedule_exec (
    lock_token VARCHAR(128),
    deadline TIMESTAMP,
    next_run_time TIMESTAMP,
    old_file_url VARCHAR(1024),
    candidate_url VARCHAR(1024),
    id            VARCHAR(20)       NOT NULL PRIMARY KEY,
    schedule_id   VARCHAR(20)       NOT NULL,
    doc_id        VARCHAR(20)       NOT NULL,
    kb_id         VARCHAR(20)       NOT NULL,
    status        VARCHAR(16)  NOT NULL,
    message       VARCHAR(512),
    start_time    TIMESTAMP,
    end_time      TIMESTAMP,
    file_name     VARCHAR(512),
    file_size     BIGINT,
    content_hash  VARCHAR(128),
    etag          VARCHAR(256),
    last_modified VARCHAR(256),
    create_time   TIMESTAMP  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time   TIMESTAMP  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_kb_refresh_deadline ON t_knowledge_document_schedule_exec(deadline) WHERE status='running';

-- 刷新对象的持久清理记录。staged 在上传前写入，published 时移除；旧文件同事务加入 pending。
CREATE TABLE t_knowledge_file_cleanup (
    deadline TIMESTAMP,
    id VARCHAR(20) PRIMARY KEY,
    doc_id VARCHAR(20) NOT NULL,
    file_url VARCHAR(1024) NOT NULL UNIQUE,
    exec_id VARCHAR(20),
    state VARCHAR(16) NOT NULL DEFAULT 'staged',
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_time TIMESTAMP,
    last_error TEXT,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_kb_file_cleanup_due ON t_knowledge_file_cleanup(next_attempt_time);

CREATE INDEX idx_schedule_time ON t_knowledge_document_schedule_exec (schedule_id, start_time);
CREATE INDEX idx_doc_id_exec ON t_knowledge_document_schedule_exec (doc_id);
COMMENT ON TABLE t_knowledge_document_schedule_exec IS '知识库文档定时刷新执行记录';

