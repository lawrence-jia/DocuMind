ALTER TABLE t_knowledge_chunk ADD COLUMN start_offset INTEGER;
ALTER TABLE t_knowledge_chunk ADD COLUMN end_offset INTEGER;
ALTER TABLE t_knowledge_chunk ADD COLUMN context_header TEXT NOT NULL DEFAULT '';
ALTER TABLE t_knowledge_chunk ADD COLUMN source_locators JSONB NOT NULL DEFAULT '[]';
ALTER TABLE t_knowledge_chunk ADD COLUMN chunk_type VARCHAR(24) NOT NULL DEFAULT 'text';
ALTER TABLE t_knowledge_chunk ADD COLUMN parent_chunk_id VARCHAR(20);
ALTER TABLE t_knowledge_chunk ADD COLUMN image_ref TEXT;
ALTER TABLE t_knowledge_chunk ADD COLUMN parse_version BIGINT;
CREATE INDEX idx_chunk_parent ON t_knowledge_chunk(parent_chunk_id) WHERE parent_chunk_id IS NOT NULL;

-- Durable image outbox: one image per parse attempt, with bounded retries and lease fencing.
CREATE TABLE t_document_image_task (
 id VARCHAR(20) PRIMARY KEY,
 doc_id VARCHAR(20) NOT NULL,
 kb_id VARCHAR(20) NOT NULL,
 task_id VARCHAR(20) NOT NULL,
 parse_version BIGINT NOT NULL,
 parent_chunk_id VARCHAR(20) NOT NULL,
 image_ref TEXT NOT NULL,
 image_key VARCHAR(64) NOT NULL,
 source_type VARCHAR(64) NOT NULL,
 source_locators JSONB NOT NULL DEFAULT '[]',
 cached_ocr TEXT NOT NULL DEFAULT '',
 ocr_enabled BOOLEAN NOT NULL DEFAULT TRUE,
 ocr_language VARCHAR(100) NOT NULL DEFAULT 'chi_sim+eng',
 model_id VARCHAR(128) NOT NULL DEFAULT '',
 status VARCHAR(16) NOT NULL DEFAULT 'pending',
 attempts INTEGER NOT NULL DEFAULT 0,
 dispatched_at TIMESTAMP,
 available_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 lease_token VARCHAR(32),
 lease_until TIMESTAMP,
 error_message VARCHAR(512),
 result_json JSONB,
 create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 UNIQUE(doc_id,parse_version,image_key),
 CHECK(status IN ('pending','running','success','failed','cancelled'))
);
CREATE INDEX idx_document_image_task_due ON t_document_image_task(status,available_at,lease_until);
CREATE INDEX idx_document_image_task_attempt ON t_document_image_task(doc_id,parse_version,status);
COMMENT ON TABLE t_document_image_task IS '切块和主索引发布后派发的图片 OCR/描述任务；按解析版本隔离并等待全部图片终态';

ALTER TABLE t_knowledge_document_chunk_log ADD COLUMN source_published BOOLEAN NOT NULL DEFAULT FALSE;
