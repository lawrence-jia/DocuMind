-- ============================================================
-- V11: Vocabulary Term-Embedding Expansion Table (Table 1)
--      & Automated Query Term Mapping Metadata (Table 2)
-- ============================================================

-- Table 1: Knowledge-base vocabulary term embeddings for high-threshold lexical expansion.
CREATE TABLE IF NOT EXISTS t_kb_term_embedding (
    kb_id           VARCHAR(20)  NOT NULL,
    collection_name VARCHAR(64)  NOT NULL,
    term            VARCHAR(128) NOT NULL,
    doc_freq        INTEGER      NOT NULL DEFAULT 1,
    embedding       vector(768)  NOT NULL,
    update_time     TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (kb_id, term)
);

CREATE INDEX IF NOT EXISTS idx_kb_term_embedding_collection
    ON t_kb_term_embedding (collection_name);

CREATE INDEX IF NOT EXISTS idx_kb_term_embedding_hnsw
    ON t_kb_term_embedding USING hnsw (embedding vector_cosine_ops);

COMMENT ON TABLE t_kb_term_embedding IS '知识库词表级向量扩词表（用于高阈值词法语义扩展）';
COMMENT ON COLUMN t_kb_term_embedding.kb_id IS '知识库ID';
COMMENT ON COLUMN t_kb_term_embedding.collection_name IS '知识库Collection';
COMMENT ON COLUMN t_kb_term_embedding.term IS '归一化词项';
COMMENT ON COLUMN t_kb_term_embedding.doc_freq IS '包含该词项的文档计数';
COMMENT ON COLUMN t_kb_term_embedding.embedding IS '词项向量';

-- Table 2: Extend existing t_query_term_mapping with provenance & confidence for automated extraction.
ALTER TABLE t_query_term_mapping
    ADD COLUMN IF NOT EXISTS source     VARCHAR(32)      NOT NULL DEFAULT 'MANUAL',
    ADD COLUMN IF NOT EXISTS confidence DOUBLE PRECISION NOT NULL DEFAULT 1.0,
    ADD COLUMN IF NOT EXISTS doc_id     VARCHAR(20),
    ADD COLUMN IF NOT EXISTS kb_id      VARCHAR(20),
    ADD COLUMN IF NOT EXISTS evidence   VARCHAR(255);

CREATE INDEX IF NOT EXISTS idx_query_term_mapping_source
    ON t_query_term_mapping (source)
    WHERE deleted = 0;

CREATE INDEX IF NOT EXISTS idx_query_term_mapping_doc_id
    ON t_query_term_mapping (doc_id)
    WHERE deleted = 0 AND doc_id IS NOT NULL;

COMMENT ON COLUMN t_query_term_mapping.source IS '规则来源: MANUAL / AUTO_RULE / AUTO_LLM / AUTO_LOG';
COMMENT ON COLUMN t_query_term_mapping.confidence IS '自动抽取置信度 (0.0~1.0)';
COMMENT ON COLUMN t_query_term_mapping.doc_id IS '自动抽取来源文档ID';
COMMENT ON COLUMN t_query_term_mapping.kb_id IS '自动抽取来源知识库ID';
COMMENT ON COLUMN t_query_term_mapping.evidence IS '自动抽取原文依据片段';
