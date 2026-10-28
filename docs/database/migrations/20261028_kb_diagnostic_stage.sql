-- 在此前知识库任务/资源生命周期迁移之后执行。
ALTER TABLE t_knowledge_document_chunk_log ADD COLUMN IF NOT EXISTS stage VARCHAR(16);
