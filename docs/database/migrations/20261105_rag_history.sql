BEGIN;

ALTER TABLE t_conversation_summary ADD COLUMN IF NOT EXISTS last_task_id VARCHAR(20);
ALTER TABLE t_conversation_summary ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;
CREATE UNIQUE INDEX IF NOT EXISTS uk_conversation_summary_active
    ON t_conversation_summary (conversation_id, user_id) WHERE deleted = 0;

COMMIT;
