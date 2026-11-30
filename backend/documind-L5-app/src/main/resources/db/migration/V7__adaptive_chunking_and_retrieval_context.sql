ALTER TABLE t_knowledge_chunk ADD COLUMN pre_chunk_id VARCHAR(20);
ALTER TABLE t_knowledge_chunk ADD COLUMN next_chunk_id VARCHAR(20);
ALTER TABLE t_knowledge_chunk ADD COLUMN relation_chunks JSONB NOT NULL DEFAULT '[]';
ALTER TABLE t_knowledge_chunk ADD COLUMN evidence_chunk_ids JSONB NOT NULL DEFAULT '[]';
ALTER TABLE t_knowledge_chunk ADD COLUMN index_content TEXT NOT NULL DEFAULT '';
UPDATE t_knowledge_chunk c SET index_content=concat_ws(E'\n',NULLIF(btrim(d.doc_name),''),CASE WHEN COALESCE(c.context_header,'')<>'' THEN c.context_header||E'\n\n'||c.content ELSE c.content END)
FROM t_knowledge_document d WHERE c.doc_id=d.id;
-- Keep Chinese lexical recall usable without requiring a server-specific tokenizer extension.
-- Source/index_content remain untouched; only the sparse-search representation is expanded.
CREATE FUNCTION documind_lexical_text(input_text TEXT) RETURNS TEXT LANGUAGE SQL IMMUTABLE PARALLEL SAFE AS $$
 WITH runs AS (
   SELECT match[1] AS body,ord FROM regexp_matches(COALESCE(input_text,''),'[㐀-䶿一-鿿𠀀-𰀀]+','g') WITH ORDINALITY AS r(match,ord)
 ), tokens AS (
   SELECT ord,pos,1 AS width,substr(body,pos,1) AS term FROM runs CROSS JOIN LATERAL generate_series(1,char_length(body)) AS p(pos)
   UNION ALL
   SELECT ord,pos,2 AS width,substr(body,pos,2) AS term FROM runs CROSS JOIN LATERAL generate_series(1,char_length(body)-1) AS p(pos)
 ) SELECT regexp_replace(COALESCE(input_text,''),'[㐀-䶿一-鿿𠀀-𰀀]+',' ','g')||' '||COALESCE(string_agg(term,' ' ORDER BY ord,pos,width),'') FROM tokens
$$;
CREATE FUNCTION documind_keyword_query(input_text TEXT) RETURNS TSQUERY LANGUAGE SQL IMMUTABLE PARALLEL SAFE AS $$
 SELECT COALESCE(string_agg(quote_literal(term),' | '),'')::tsquery
 FROM unnest(tsvector_to_array(to_tsvector('simple',documind_lexical_text(input_text)))) AS words(term)
$$;
ALTER TABLE t_knowledge_chunk ADD COLUMN search_vector TSVECTOR GENERATED ALWAYS AS (to_tsvector('simple',documind_lexical_text(index_content))) STORED;
CREATE INDEX idx_chunk_fts ON t_knowledge_chunk USING GIN(search_vector) WHERE deleted=0 AND enabled=1 AND chunk_type<>'parent_text';
ALTER TABLE t_knowledge_document ADD COLUMN chunking_diagnostics JSONB;
ALTER TABLE t_knowledge_document_chunk_log ADD COLUMN chunking_diagnostics JSONB;
ALTER TABLE t_knowledge_document ALTER COLUMN chunk_strategy SET DEFAULT 'auto';
ALTER TABLE t_knowledge_document ALTER COLUMN chunk_config SET DEFAULT '{"chunkSize":512,"overlapSize":80,"enableParentChild":false}'::jsonb;

-- Optional post-processing runs after text/image publication; model calls never occur while splitting.
CREATE TABLE t_document_postprocess (
 id VARCHAR(20) PRIMARY KEY,doc_id VARCHAR(20) NOT NULL,kb_id VARCHAR(20) NOT NULL,task_id VARCHAR(20) NOT NULL,
 parse_version BIGINT NOT NULL,config JSONB NOT NULL,status VARCHAR(16) NOT NULL DEFAULT 'pending',
 attempts INTEGER NOT NULL DEFAULT 0,available_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 lease_token VARCHAR(32),lease_until TIMESTAMP,error_message VARCHAR(512),
 create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 UNIQUE(doc_id,parse_version),CHECK(status IN ('pending','running','success','failed','cancelled'))
);
CREATE INDEX idx_postprocess_due ON t_document_postprocess(status,available_at,lease_until);
CREATE TABLE t_chunk_entity (
 kb_id VARCHAR(20) NOT NULL,doc_id VARCHAR(20) NOT NULL,chunk_id VARCHAR(20) NOT NULL,entity_key VARCHAR(256) NOT NULL,
 PRIMARY KEY(kb_id,chunk_id,entity_key)
);
CREATE INDEX idx_chunk_entity_lookup ON t_chunk_entity(kb_id,entity_key);
CREATE TABLE t_chunk_graph_edge (
 kb_id VARCHAR(20) NOT NULL,doc_id VARCHAR(20) NOT NULL,source_entity VARCHAR(256) NOT NULL,target_entity VARCHAR(256) NOT NULL,
 PRIMARY KEY(kb_id,doc_id,source_entity,target_entity)
);
COMMENT ON COLUMN t_knowledge_chunk.index_content IS '文档标题 + ContextHeader + 原文，供向量和全文索引；不改写 content';

-- Upgrade existing positive-window documents to the adaptive implementation.
-- Explicit historical -1 documents retain their intentional no-chunk behavior.
WITH params AS (
 SELECT id,CASE WHEN chunk_strategy='structure_aware' THEN chunk_config->>'targetChars' ELSE chunk_config->>'chunkSize' END AS raw_size,
 CASE WHEN chunk_strategy='structure_aware' THEN chunk_config->>'overlapChars' ELSE chunk_config->>'overlapSize' END AS raw_overlap,
 CASE WHEN chunk_strategy='structure_aware' THEN 1400 ELSE 512 END AS default_size,
 CASE WHEN chunk_strategy='structure_aware' THEN 0 ELSE 80 END AS default_overlap
 FROM t_knowledge_document WHERE chunk_strategy IN ('fixed_size','structure_aware') AND COALESCE(chunk_config->>'chunkSize','512')<>'-1'
), old AS (
 SELECT id,CASE WHEN raw_size ~ '^-?[0-9]{1,7}$' THEN raw_size::int ELSE default_size END AS size,
 CASE WHEN raw_overlap ~ '^-?[0-9]{1,7}$' THEN raw_overlap::int ELSE default_overlap END AS overlap FROM params
)
UPDATE t_knowledge_document d SET chunk_strategy='auto',chunk_config=jsonb_build_object('chunkSize',GREATEST(1,LEAST(100000,old.size)),'overlapSize',GREATEST(0,LEAST(old.overlap,GREATEST(1,LEAST(100000,old.size))-1)),'enableParentChild',false)
FROM old WHERE old.id=d.id;
