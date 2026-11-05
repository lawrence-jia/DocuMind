BEGIN;

ALTER TABLE t_message ADD COLUMN IF NOT EXISTS sources JSONB NOT NULL DEFAULT '[]'::jsonb;

CREATE TABLE IF NOT EXISTS t_chat_task (
    id                   VARCHAR(20) NOT NULL PRIMARY KEY,
    user_id              VARCHAR(20) NOT NULL,
    conversation_id      VARCHAR(20) NOT NULL,
    request_id           VARCHAR(64) NOT NULL,
    request_fingerprint  VARCHAR(64) NOT NULL,
    kb_id                VARCHAR(20) NOT NULL,
    user_message_id      VARCHAR(20) NOT NULL REFERENCES t_message(id),
    assistant_message_id VARCHAR(20) NOT NULL REFERENCES t_message(id),
    status               VARCHAR(16) NOT NULL CHECK (status IN ('RUNNING', 'SUCCESS', 'FAILED', 'CANCELLED')),
    error_code           VARCHAR(32),
    error_message        VARCHAR(255),
    deadline_at          TIMESTAMP NOT NULL,
    finished_at          TIMESTAMP,
    create_time          TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time          TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_chat_task_request UNIQUE (user_id, request_id),
    CONSTRAINT uk_chat_task_answer UNIQUE (assistant_message_id),
    CONSTRAINT fk_chat_task_conversation FOREIGN KEY (conversation_id, user_id)
        REFERENCES t_conversation(conversation_id, user_id),
    CONSTRAINT ck_chat_task_finished CHECK ((status = 'RUNNING') = (finished_at IS NULL))
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_chat_task_running
    ON t_chat_task (conversation_id, user_id) WHERE status = 'RUNNING';
CREATE INDEX IF NOT EXISTS idx_chat_task_deadline
    ON t_chat_task (deadline_at) WHERE status = 'RUNNING';
CREATE INDEX IF NOT EXISTS idx_chat_task_conversation
    ON t_chat_task (conversation_id, user_id, create_time);

COMMIT;
