ALTER TABLE t_knowledge_document ADD COLUMN file_hash VARCHAR(64);
CREATE INDEX idx_document_import_hash ON t_knowledge_document(kb_id, file_hash) WHERE deleted = 0;
ALTER TABLE t_knowledge_document ADD COLUMN parser_engine VARCHAR(32) NOT NULL DEFAULT 'auto';
ALTER TABLE t_knowledge_document ADD COLUMN parser_config JSONB NOT NULL DEFAULT '{}';

CREATE TABLE t_knowledge_document_extraction (
    id VARCHAR(64) PRIMARY KEY,
    doc_id VARCHAR(64) NOT NULL REFERENCES t_knowledge_document(id) ON DELETE CASCADE,
    source_key VARCHAR(64) NOT NULL,
    result_json JSONB NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_document_extraction_doc ON t_knowledge_document_extraction(doc_id);

CREATE TABLE t_knowledge_document_asset (
    extraction_id VARCHAR(64) NOT NULL REFERENCES t_knowledge_document_extraction(id) ON DELETE CASCADE,
    id VARCHAR(64) NOT NULL,
    mime_type VARCHAR(64) NOT NULL,
    content BYTEA NOT NULL,
    PRIMARY KEY (extraction_id, id)
);
COMMENT ON TABLE t_knowledge_document_extraction IS '文档提取缓存，保留 Markdown、来源定位与图片元数据，不含检索分块';
