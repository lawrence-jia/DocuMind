CREATE TABLE t_retrieval_patch (
    id varchar(20) PRIMARY KEY,
    kb_id varchar(20) NOT NULL,
    kind varchar(12) NOT NULL CHECK (kind IN ('question','interval','wiki')),
    identity_key varchar(64) NOT NULL,
    sample_ref varchar(256) NOT NULL,
    search_text text NOT NULL,
    topic varchar(100) NOT NULL DEFAULT '',
    section_title varchar(180) NOT NULL DEFAULT '',
    wiki_page_id varchar(20),
    wiki_revision integer,
    embedding vector(768),
    embedding_model varchar(128),
    status varchar(10) NOT NULL DEFAULT 'draft' CHECK (status IN ('draft','active','withdrawn')),
    search_vector tsvector GENERATED ALWAYS AS
        (to_tsvector('simple',documind_lexical_text(search_text))) STORED,
    UNIQUE (kb_id, identity_key)
);
CREATE INDEX idx_retrieval_patch_fts ON t_retrieval_patch USING gin(search_vector);
CREATE INDEX idx_retrieval_patch_kb ON t_retrieval_patch(kb_id, status);
CREATE UNIQUE INDEX idx_retrieval_wiki_section ON t_retrieval_patch(kb_id,topic,section_title)
    WHERE kind='wiki' AND status='active';
CREATE TABLE t_retrieval_patch_source (
    patch_id varchar(20) NOT NULL REFERENCES t_retrieval_patch(id) ON DELETE CASCADE,
    ordinal integer NOT NULL,
    doc_id varchar(20) NOT NULL,
    chunk_id varchar(20) NOT NULL,
    parse_version bigint NOT NULL,
    content_stamp text NOT NULL,
    from_cp integer NOT NULL,
    to_cp integer NOT NULL CHECK (to_cp > from_cp AND from_cp >= 0),
    PRIMARY KEY(patch_id,ordinal),
    UNIQUE(patch_id,chunk_id)
);
CREATE INDEX idx_retrieval_patch_source_doc ON t_retrieval_patch_source(doc_id,parse_version);

-- Used by publication and recall. A multi-source patch disappears as a unit
-- when any supporting chunk, parent or published document is unavailable.
CREATE VIEW v_retrieval_patch_source AS
SELECT s.*, p.kb_id, d.doc_name, d.file_type, c.start_offset, c.end_offset,
       c.source_locators, substr(c.content,s.from_cp+1,s.to_cp-s.from_cp) AS excerpt
FROM t_retrieval_patch_source s
JOIN t_retrieval_patch p ON p.id=s.patch_id
JOIN t_knowledge_base kb ON kb.id=p.kb_id AND kb.deleted=0
JOIN t_knowledge_document d ON d.id=s.doc_id AND d.kb_id=p.kb_id
    AND d.enabled=1 AND d.deleted=0 AND d.chunk_version=s.parse_version
JOIN t_knowledge_chunk c ON c.id=s.chunk_id AND c.doc_id=d.id AND c.kb_id=kb.id
    AND coalesce(c.parse_version,d.chunk_version)=s.parse_version AND c.enabled=1 AND c.deleted=0 AND c.published
    AND c.chunk_type='text' AND char_length(c.content)>=s.to_cp
    AND md5(jsonb_build_array(c.content,c.start_offset,c.end_offset,c.source_locators,c.parent_chunk_id)::text)=s.content_stamp
WHERE c.parent_chunk_id IS NULL OR EXISTS (
    SELECT 1 FROM t_knowledge_chunk parent
    WHERE parent.id=c.parent_chunk_id AND parent.kb_id=c.kb_id AND parent.doc_id=c.doc_id
      AND parent.enabled=1 AND parent.deleted=0 AND parent.published
      AND (parent.parent_chunk_id IS NULL OR EXISTS (
        SELECT 1 FROM t_knowledge_chunk gp WHERE gp.id=parent.parent_chunk_id
          AND gp.kb_id=c.kb_id AND gp.doc_id=c.doc_id AND gp.enabled=1 AND gp.deleted=0 AND gp.published
      ))
);
CREATE VIEW v_retrieval_current_patch AS
SELECT p.* FROM t_retrieval_patch p
WHERE EXISTS (SELECT 1 FROM t_retrieval_patch_source s WHERE s.patch_id=p.id)
  AND NOT EXISTS (
    SELECT 1 FROM t_retrieval_patch_source s WHERE s.patch_id=p.id
    AND NOT EXISTS (SELECT 1 FROM v_retrieval_patch_source v
                    WHERE v.patch_id=s.patch_id AND v.ordinal=s.ordinal)
  );

-- Keep the materialized Wiki content out of use after source edits. Ordinary
-- search still checks every referenced part in its own statement snapshot.
CREATE FUNCTION documind_dirty_feedback_wiki() RETURNS trigger LANGUAGE plpgsql AS '
BEGIN
  IF TG_TABLE_NAME = ''t_knowledge_document'' THEN
    UPDATE t_wiki_page w SET dirty=true FROM t_retrieval_patch p
      JOIN t_retrieval_patch_source s ON s.patch_id=p.id
      WHERE w.id=p.wiki_page_id AND NOT w.dirty AND p.status=''active'' AND s.doc_id=OLD.id;
  ELSE
    UPDATE t_wiki_page w SET dirty=true FROM t_retrieval_patch p
      JOIN t_retrieval_patch_source s ON s.patch_id=p.id
      WHERE w.id=p.wiki_page_id AND NOT w.dirty AND p.status=''active'' AND s.doc_id=OLD.doc_id
      AND (s.chunk_id=OLD.id OR EXISTS (
        SELECT 1 FROM t_knowledge_chunk c LEFT JOIN t_knowledge_chunk par ON par.id=c.parent_chunk_id
        WHERE c.id=s.chunk_id AND (c.parent_chunk_id=OLD.id OR par.parent_chunk_id=OLD.id)));
  END IF;
  RETURN NULL;
END';
CREATE TRIGGER dirty_feedback_doc AFTER UPDATE OF enabled,deleted,chunk_version OR DELETE
 ON t_knowledge_document FOR EACH ROW EXECUTE FUNCTION documind_dirty_feedback_wiki();
CREATE TRIGGER dirty_feedback_chunk AFTER UPDATE OF content,source_locators,start_offset,end_offset,
 enabled,deleted,published,parse_version,parent_chunk_id OR DELETE
 ON t_knowledge_chunk FOR EACH ROW EXECUTE FUNCTION documind_dirty_feedback_wiki();
