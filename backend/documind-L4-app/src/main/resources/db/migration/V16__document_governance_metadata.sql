ALTER TABLE t_knowledge_document
    ADD COLUMN doc_family_id VARCHAR(64),
    ADD COLUMN version_label VARCHAR(64),
    ADD COLUMN supersedes_doc_id VARCHAR(64),
    ADD COLUMN lifecycle_status VARCHAR(16) NOT NULL DEFAULT 'active'
        CHECK (lifecycle_status IN ('draft', 'active', 'superseded', 'archived')),
    ADD COLUMN effective_from TIMESTAMPTZ,
    ADD COLUMN effective_to TIMESTAMPTZ,
    ADD COLUMN authority_tier SMALLINT NOT NULL DEFAULT 2 CHECK (authority_tier BETWEEN 1 AND 4),
    ADD CONSTRAINT document_effective_period
        CHECK (effective_from IS NULL OR effective_to IS NULL OR effective_from < effective_to);

UPDATE t_knowledge_document SET doc_family_id=id WHERE doc_family_id IS NULL;

CREATE INDEX idx_knowledge_document_governance
    ON t_knowledge_document (kb_id, lifecycle_status, effective_from, effective_to);
CREATE INDEX idx_knowledge_document_family ON t_knowledge_document (kb_id, doc_family_id);

-- Keep the default views for callers outside a retrieval request. Retrieval passes one
-- explicit timestamp through keyword/vector patches and revalidation.
CREATE VIEW v_retrieval_patch_source_candidate AS
SELECT s.*, p.kb_id, d.doc_name, d.file_type, c.start_offset, c.end_offset,
       c.source_locators, substr(c.content,s.from_cp+1,s.to_cp-s.from_cp) AS excerpt,
       d.authority_tier, d.version_label, d.effective_from, d.effective_to
FROM t_retrieval_patch_source s
JOIN t_retrieval_patch p ON p.id=s.patch_id
JOIN t_knowledge_base kb ON kb.id=p.kb_id AND kb.deleted=0
JOIN t_knowledge_document d ON d.id=s.doc_id AND d.kb_id=p.kb_id
    AND d.lifecycle_status='active' AND d.enabled=1 AND d.deleted=0 AND d.published_parse_version=s.parse_version
JOIN t_knowledge_chunk c ON c.id=s.chunk_id AND c.doc_id=d.id AND c.kb_id=kb.id
    AND c.parse_version=s.parse_version AND c.enabled=1 AND c.deleted=0 AND c.published
    AND c.chunk_type='text' AND char_length(c.content)>=s.to_cp
    AND md5(jsonb_build_array(c.content,c.start_offset,c.end_offset,c.source_locators,c.parent_chunk_id)::text)=s.content_stamp
WHERE c.parent_chunk_id IS NULL OR EXISTS (
    SELECT 1 FROM t_knowledge_chunk parent
    WHERE parent.id=c.parent_chunk_id AND parent.kb_id=c.kb_id AND parent.doc_id=c.doc_id
      AND parent.parse_version=s.parse_version AND parent.enabled=1 AND parent.deleted=0 AND parent.published
      AND (parent.parent_chunk_id IS NULL OR EXISTS (
        SELECT 1 FROM t_knowledge_chunk gp WHERE gp.id=parent.parent_chunk_id
          AND gp.kb_id=c.kb_id AND gp.doc_id=c.doc_id AND gp.parse_version=s.parse_version AND gp.enabled=1 AND gp.deleted=0 AND gp.published
      ))
);

CREATE FUNCTION documind_retrieval_patch_source_at(as_of TIMESTAMPTZ)
RETURNS SETOF v_retrieval_patch_source_candidate
LANGUAGE sql STABLE AS $$
    SELECT s.* FROM v_retrieval_patch_source_candidate s
    WHERE (s.effective_from IS NULL OR s.effective_from <= as_of)
      AND (s.effective_to IS NULL OR s.effective_to > as_of)
$$;

CREATE OR REPLACE VIEW v_retrieval_patch_source AS
SELECT patch_id, ordinal, doc_id, chunk_id, parse_version, content_stamp, from_cp, to_cp,
       kb_id, doc_name, file_type, start_offset, end_offset, source_locators, excerpt,
       authority_tier, version_label, effective_from, effective_to
FROM documind_retrieval_patch_source_at(CURRENT_TIMESTAMP);

CREATE FUNCTION documind_current_retrieval_patch_at(as_of TIMESTAMPTZ)
RETURNS SETOF t_retrieval_patch
LANGUAGE sql STABLE AS $$
    SELECT p.* FROM t_retrieval_patch p
    WHERE EXISTS (SELECT 1 FROM t_retrieval_patch_source s WHERE s.patch_id=p.id)
      AND NOT EXISTS (
        SELECT 1 FROM t_retrieval_patch_source s WHERE s.patch_id=p.id
        AND NOT EXISTS (SELECT 1 FROM documind_retrieval_patch_source_at(as_of) v
                        WHERE v.patch_id=s.patch_id AND v.ordinal=s.ordinal)
      )
$$;

CREATE OR REPLACE VIEW v_retrieval_current_patch AS
SELECT * FROM documind_current_retrieval_patch_at(CURRENT_TIMESTAMP);
