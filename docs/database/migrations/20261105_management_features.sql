-- Ragent 基础管理能力增量迁移。先应用已有会话/历史迁移，再执行本文件。
-- 不清空数据；重复意图码或重复反馈键会令事务失败，应先人工处理冲突。
BEGIN;
CREATE TABLE IF NOT EXISTS t_message_feedback (
    id              VARCHAR(20)       NOT NULL PRIMARY KEY,
    message_id      VARCHAR(20)       NOT NULL,
    conversation_id VARCHAR(20)  NOT NULL,
    user_id         VARCHAR(20)  NOT NULL,
    vote            SMALLINT     NOT NULL,
    event_version   BIGINT       NOT NULL DEFAULT 0,
    reason          VARCHAR(255),
    comment         VARCHAR(1024),
    create_time     TIMESTAMP  NOT NULL,
    update_time     TIMESTAMP  NOT NULL,
    deleted         SMALLINT     NOT NULL DEFAULT 0,
    CONSTRAINT uk_msg_user UNIQUE (message_id, user_id)
);

CREATE TABLE IF NOT EXISTS t_sample_question (
    id          VARCHAR(20)        NOT NULL PRIMARY KEY,
    title       VARCHAR(64),
    description VARCHAR(255),
    question    VARCHAR(255) NOT NULL,
    create_time TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
    deleted     SMALLINT      DEFAULT 0
);

CREATE TABLE IF NOT EXISTS t_biz_change_log (
    id               VARCHAR(20)  NOT NULL PRIMARY KEY,
    biz_type         VARCHAR(64)  NOT NULL,
    biz_id           VARCHAR(64)  NOT NULL,
    operation_type   VARCHAR(32)  NOT NULL,
    action_desc      VARCHAR(512),
    before_snapshot  JSONB,
    after_snapshot   JSONB,
    change_diff      JSONB,
    operator_id      VARCHAR(64),
    operator_name    VARCHAR(128),
    operator_role    VARCHAR(64),
    success          BOOLEAN      NOT NULL DEFAULT TRUE,
    error_message    TEXT,
    class_name       VARCHAR(255),
    method_name      VARCHAR(255),
    ip               VARCHAR(64),
    user_agent       VARCHAR(512),
    create_time      TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS t_intent_node (
    id                    VARCHAR(20)       NOT NULL PRIMARY KEY,
    kb_id                 VARCHAR(20),
    intent_code           VARCHAR(64)  NOT NULL,
    name                  VARCHAR(64)  NOT NULL,
    level                 SMALLINT     NOT NULL,
    parent_code           VARCHAR(64),
    description           VARCHAR(512),
    examples              TEXT,
    collection_name       VARCHAR(128),
    top_k                 INTEGER,
    mcp_tool_id           VARCHAR(128),
    kind                  SMALLINT     NOT NULL DEFAULT 0,
    prompt_snippet        TEXT,
    prompt_template       TEXT,
    param_prompt_template TEXT,
    sort_order            INTEGER      NOT NULL DEFAULT 0,
    enabled               SMALLINT     NOT NULL DEFAULT 1,
    create_by             VARCHAR(20),
    update_by             VARCHAR(20),
    create_time           TIMESTAMP  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time           TIMESTAMP  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted               SMALLINT     NOT NULL DEFAULT 0
);
ALTER TABLE t_chat_task ALTER COLUMN kb_id DROP NOT NULL;
ALTER TABLE t_message_feedback ADD COLUMN IF NOT EXISTS event_version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE t_intent_node ADD COLUMN IF NOT EXISTS collection_names JSONB NOT NULL DEFAULT '[]'::jsonb;
ALTER TABLE t_intent_node ADD COLUMN IF NOT EXISTS require_confirm SMALLINT NOT NULL DEFAULT 0;
UPDATE t_intent_node SET collection_names=jsonb_build_array(collection_name)
 WHERE collection_name IS NOT NULL AND collection_name <> '' AND (collection_names IS NULL OR collection_names='[]'::jsonb);
CREATE UNIQUE INDEX IF NOT EXISTS uk_msg_user ON t_message_feedback(message_id,user_id);
CREATE UNIQUE INDEX IF NOT EXISTS uk_intent_code_active ON t_intent_node(intent_code) WHERE deleted=0;
CREATE INDEX IF NOT EXISTS idx_intent_parent ON t_intent_node(parent_code) WHERE deleted=0;
CREATE INDEX IF NOT EXISTS idx_management_sample_deleted ON t_sample_question(deleted);
CREATE INDEX IF NOT EXISTS idx_management_audit_biz ON t_biz_change_log(biz_type,biz_id);
CREATE INDEX IF NOT EXISTS idx_management_audit_time ON t_biz_change_log(create_time);
CREATE INDEX IF NOT EXISTS idx_management_audit_operator ON t_biz_change_log(operator_id);
COMMENT ON COLUMN t_message_feedback.event_version IS '服务端受理版本，阻止旧反馈事件覆盖较新提交/取消';
COMMENT ON COLUMN t_intent_node.collection_names IS '关联知识库的 Collection 列表，兼容旧单库字段';
COMMIT;
