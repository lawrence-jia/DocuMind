-- 先执行 20261028_kb_task_versions.sql 和 20261028_kb_names.sql。升级前停止旧版刷新任务。
BEGIN;
ALTER TABLE t_knowledge_document_schedule_exec
    ADD COLUMN IF NOT EXISTS lock_token VARCHAR(128),
    ADD COLUMN IF NOT EXISTS deadline TIMESTAMP,
    ADD COLUMN IF NOT EXISTS next_run_time TIMESTAMP,
    ADD COLUMN IF NOT EXISTS old_file_url VARCHAR(1024),
    ADD COLUMN IF NOT EXISTS candidate_url VARCHAR(1024);

-- 结束无法按新协议恢复的旧执行。只处理没有 deadline 的旧 running 记录。
UPDATE t_knowledge_document SET status='failed',update_time=CURRENT_TIMESTAMP
WHERE status='running' AND chunk_task_id IN (
    SELECT id FROM t_knowledge_document_schedule_exec WHERE status='running' AND deadline IS NULL
);
UPDATE t_knowledge_document_chunk_log SET status='failed',error_message='升级刷新生命周期，旧任务已结束',end_time=CURRENT_TIMESTAMP
WHERE status IN ('pending','running') AND id IN (
    SELECT id FROM t_knowledge_document_schedule_exec WHERE status='running' AND deadline IS NULL
);
UPDATE t_knowledge_document_schedule s SET lock_owner=NULL,lock_until=NULL
WHERE EXISTS (
    SELECT 1 FROM t_knowledge_document_schedule_exec e JOIN t_knowledge_document_chunk_log t ON t.id=e.id
    WHERE e.schedule_id=s.id AND e.status='running' AND e.deadline IS NULL AND t.schedule_token=s.lock_owner
);
UPDATE t_knowledge_document_schedule_exec SET status='failed',message='升级刷新生命周期，旧执行已结束',end_time=CURRENT_TIMESTAMP
WHERE status='running' AND deadline IS NULL;
CREATE INDEX IF NOT EXISTS idx_kb_refresh_deadline ON t_knowledge_document_schedule_exec(deadline) WHERE status='running';

CREATE TABLE IF NOT EXISTS t_knowledge_file_cleanup (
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
CREATE INDEX IF NOT EXISTS idx_kb_file_cleanup_due ON t_knowledge_file_cleanup(next_attempt_time);
COMMIT;
