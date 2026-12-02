ALTER TABLE t_knowledge_document ADD COLUMN published_parse_version BIGINT NOT NULL DEFAULT 0;

-- An accepted task can already own chunk_version while the previous version is still served.
-- Keep interrupted builds on a prior version when no versioned source has been published.
WITH published AS (
    SELECT doc_id, max(parse_version) AS version
    FROM t_knowledge_chunk WHERE published AND deleted=0 GROUP BY doc_id
)
UPDATE t_knowledge_document d SET published_parse_version=COALESCE(
    (SELECT p.version FROM published p WHERE p.doc_id=d.id),
    CASE WHEN d.status NOT IN ('running','finalizing') AND NOT EXISTS (
        SELECT 1 FROM t_knowledge_chunk c
        WHERE c.doc_id=d.id AND c.parse_version=d.chunk_version AND NOT c.published AND c.deleted=0
    ) AND NOT EXISTS (
        SELECT 1 FROM t_document_index_allocation a
        WHERE a.doc_id=d.id AND a.parse_version=d.chunk_version AND a.owner_key='source' AND a.status='reserved'
    ) THEN d.chunk_version ELSE greatest(d.chunk_version-1,0) END
);

-- Normalize historical/manual chunks and move their V9 legacy charge with them.
-- This metadata backfill does not change the source content of existing feedback patches.
DROP TRIGGER dirty_feedback_chunk ON t_knowledge_chunk;
WITH moved AS (
    DELETE FROM t_document_index_allocation a USING t_knowledge_document d
    WHERE a.doc_id=d.id AND a.owner_key='legacy' AND a.parse_version=0 AND d.published_parse_version<>0
      AND EXISTS (
          SELECT 1 FROM t_knowledge_chunk c
          WHERE c.doc_id=d.id AND c.parse_version IS NULL AND c.published AND c.deleted=0
      )
    RETURNING a.doc_id,d.published_parse_version,a.owner_key,a.kb_id,a.scope_id,a.bytes,a.status
)
INSERT INTO t_document_index_allocation(doc_id,parse_version,owner_key,kb_id,scope_id,bytes,status)
SELECT * FROM moved
ON CONFLICT(doc_id,parse_version,owner_key) DO UPDATE
SET bytes=t_document_index_allocation.bytes+EXCLUDED.bytes;

UPDATE t_knowledge_chunk c SET parse_version=d.published_parse_version
FROM t_knowledge_document d WHERE d.id=c.doc_id AND c.parse_version IS NULL AND c.published;

-- Legacy document-level graph edges have no chunk ID to use for version-scoped retirement.
ALTER TABLE t_chunk_graph_edge ADD COLUMN parse_version BIGINT NOT NULL DEFAULT 0;
UPDATE t_chunk_graph_edge e SET parse_version=d.published_parse_version
FROM t_knowledge_document d WHERE d.id=e.doc_id;

CREATE OR REPLACE VIEW v_retrieval_patch_source AS
SELECT s.*, p.kb_id, d.doc_name, d.file_type, c.start_offset, c.end_offset,
       c.source_locators, substr(c.content,s.from_cp+1,s.to_cp-s.from_cp) AS excerpt
FROM t_retrieval_patch_source s
JOIN t_retrieval_patch p ON p.id=s.patch_id
JOIN t_knowledge_base kb ON kb.id=p.kb_id AND kb.deleted=0
JOIN t_knowledge_document d ON d.id=s.doc_id AND d.kb_id=p.kb_id
    AND d.enabled=1 AND d.deleted=0 AND d.published_parse_version=s.parse_version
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

DROP TRIGGER dirty_feedback_doc ON t_knowledge_document;
CREATE TRIGGER dirty_feedback_doc AFTER UPDATE OF enabled,deleted,published_parse_version OR DELETE
 ON t_knowledge_document FOR EACH ROW EXECUTE FUNCTION documind_dirty_feedback_wiki();
CREATE TRIGGER dirty_feedback_chunk AFTER UPDATE OF content,source_locators,start_offset,end_offset,
 enabled,deleted,published,parse_version,parent_chunk_id OR DELETE
 ON t_knowledge_chunk FOR EACH ROW EXECUTE FUNCTION documind_dirty_feedback_wiki();
