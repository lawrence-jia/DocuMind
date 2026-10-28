-- 升级前停止旧版生产者、消费者和定时任务；升级完成后再恢复流量。
-- 旧消息没有任务 ID/版本，新消费者会跳过，未完成的旧任务需要用户重新提交。
BEGIN;
ALTER TABLE t_knowledge_document
    ADD COLUMN IF NOT EXISTS chunk_task_id VARCHAR(20),
    ADD COLUMN IF NOT EXISTS chunk_version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE t_knowledge_document_chunk_log
    ADD COLUMN IF NOT EXISTS task_version BIGINT,
    ADD COLUMN IF NOT EXISTS deadline TIMESTAMP,
    ADD COLUMN IF NOT EXISTS schedule_id VARCHAR(20),
    ADD COLUMN IF NOT EXISTS schedule_token VARCHAR(128);

-- 仅结束没有新协议身份的旧任务；保留原分块、向量和计数。
UPDATE t_knowledge_document_chunk_log
SET status = 'failed', error_message = '升级任务版本协议，旧任务已结束，请重新提交',
    end_time = CURRENT_TIMESTAMP, update_time = CURRENT_TIMESTAMP
WHERE status = 'running' AND task_version IS NULL;
UPDATE t_knowledge_document
SET status = 'failed', update_time = CURRENT_TIMESTAMP
WHERE status = 'running' AND chunk_task_id IS NULL;

UPDATE t_knowledge_document_schedule_exec AS execution
SET status = 'failed', message = '升级任务版本协议，旧任务已结束，请重新提交', end_time = CURRENT_TIMESTAMP
WHERE status = 'running' AND NOT EXISTS (
    SELECT 1 FROM t_knowledge_document_chunk_log AS task
    WHERE task.id = execution.id AND task.task_version IS NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_chunk_task_deadline
    ON t_knowledge_document_chunk_log(deadline) WHERE status IN ('pending','running');
COMMENT ON COLUMN t_knowledge_document.chunk_task_id IS '最近一次分块任务 ID，关联分块日志主键';
COMMENT ON COLUMN t_knowledge_document.chunk_version IS '文档分块/配置版本，用于拒绝过期任务';
COMMENT ON COLUMN t_knowledge_document_chunk_log.task_version IS '本次提交时取得的文档版本，历史日志为空';
COMMENT ON COLUMN t_knowledge_document_chunk_log.deadline IS '从提交起的截止时间，超时仅失败，不重试';
COMMIT;
