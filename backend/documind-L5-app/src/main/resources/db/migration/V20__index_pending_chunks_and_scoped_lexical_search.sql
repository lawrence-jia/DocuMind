-- Recovery reads only unpublished, versioned chunks. Most knowledge bases contain none.
CREATE INDEX idx_chunk_pending_publication
    ON t_knowledge_chunk (doc_id, parse_version)
    WHERE NOT published AND parse_version IS NOT NULL;

-- Lexical statistics count serving chunks per knowledge base.
CREATE INDEX idx_chunk_serving_kb
    ON t_knowledge_chunk (kb_id)
    WHERE serving_eligible = TRUE;

-- A multi-column GIN can intersect the knowledge-base and lexeme postings before heap reads.
-- Keep the existing partial predicate so unscoped full-text callers can still use the same index.
CREATE EXTENSION IF NOT EXISTS btree_gin;
CREATE INDEX idx_chunk_fts_scoped
    ON t_knowledge_chunk USING GIN (kb_id, search_vector)
    WHERE deleted = 0 AND enabled = 1 AND chunk_type <> 'parent_text';
DROP INDEX idx_chunk_fts;
ALTER INDEX idx_chunk_fts_scoped RENAME TO idx_chunk_fts;
