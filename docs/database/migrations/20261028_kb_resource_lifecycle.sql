-- 先执行 task_versions、kb_names、kb_refresh_cleanup 三个迁移，升级前停止旧版服务。
BEGIN;
ALTER TABLE t_knowledge_base
    ADD COLUMN IF NOT EXISTS init_status VARCHAR(16) NOT NULL DEFAULT 'ready',
    ADD COLUMN IF NOT EXISTS init_error TEXT,
    ADD COLUMN IF NOT EXISTS next_init_time TIMESTAMP;
CREATE INDEX IF NOT EXISTS idx_kb_init_due ON t_knowledge_base(next_init_time)
    WHERE deleted=0 AND init_status IN ('initializing','failed');
ALTER TABLE t_knowledge_file_cleanup ADD COLUMN IF NOT EXISTS deadline TIMESTAMP;
COMMIT;
