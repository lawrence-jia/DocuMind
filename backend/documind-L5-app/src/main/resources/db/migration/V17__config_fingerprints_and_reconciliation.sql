ALTER TABLE t_knowledge_document
    ADD COLUMN parse_fingerprint VARCHAR(64),
    ADD COLUMN chunk_fingerprint VARCHAR(64),
    ADD COLUMN index_fingerprint VARCHAR(64),
    ADD COLUMN published_config JSONB,
    ADD COLUMN missing_since TIMESTAMPTZ;

ALTER TABLE t_knowledge_document_chunk_log ADD COLUMN reprocess_stage VARCHAR(8);

CREATE INDEX idx_knowledge_document_active_hash ON t_knowledge_document (kb_id, file_hash, id)
    WHERE deleted=0 AND lifecycle_status='active' AND file_hash IS NOT NULL;

-- Patch views already exclude inactive sources. Also invalidate Wiki materializations.
DROP TRIGGER dirty_feedback_doc ON t_knowledge_document;
CREATE TRIGGER dirty_feedback_doc AFTER UPDATE OF enabled,deleted,published_parse_version,
    lifecycle_status,effective_from,effective_to OR DELETE
    ON t_knowledge_document FOR EACH ROW EXECUTE FUNCTION documind_dirty_feedback_wiki();
