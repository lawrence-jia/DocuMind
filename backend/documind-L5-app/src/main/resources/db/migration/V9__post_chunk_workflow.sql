ALTER TABLE t_knowledge_base ALTER COLUMN embedding_model DROP NOT NULL;
ALTER TABLE t_knowledge_base ADD COLUMN vector_enabled BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE t_knowledge_base ADD COLUMN keyword_enabled BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE t_knowledge_base ADD COLUMN storage_scope_id VARCHAR(64) NOT NULL DEFAULT 'default';
ALTER TABLE t_knowledge_base ADD COLUMN enrichment_config JSONB;
ALTER TABLE t_knowledge_document ADD COLUMN processing_stage VARCHAR(32);
ALTER TABLE t_knowledge_document ADD COLUMN pending_subtasks_count INTEGER NOT NULL DEFAULT 0 CHECK(pending_subtasks_count>=0);
ALTER TABLE t_knowledge_document ADD COLUMN processing_errors JSONB NOT NULL DEFAULT '[]';
ALTER TABLE t_knowledge_document ADD COLUMN summary TEXT;
ALTER TABLE t_knowledge_document ADD COLUMN summary_profile JSONB;
ALTER TABLE t_knowledge_chunk ADD COLUMN generation_task_id VARCHAR(20);
ALTER TABLE t_knowledge_chunk ADD COLUMN published BOOLEAN NOT NULL DEFAULT TRUE;
CREATE INDEX idx_chunk_published_attempt ON t_knowledge_chunk(doc_id,parse_version,published) WHERE deleted=0;
CREATE TABLE t_document_processing_stage (
 doc_id VARCHAR(20) NOT NULL,parse_version BIGINT NOT NULL,stage VARCHAR(32) NOT NULL,status VARCHAR(16) NOT NULL,
 details JSONB NOT NULL DEFAULT '{}',error_message VARCHAR(512),started_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,finished_at TIMESTAMP,
 PRIMARY KEY(doc_id,parse_version,stage)
);
CREATE TABLE t_index_storage_scope(id VARCHAR(64) PRIMARY KEY,quota_bytes BIGINT NOT NULL DEFAULT 0 CHECK(quota_bytes>=0));
INSERT INTO t_index_storage_scope(id) VALUES ('default');
CREATE TABLE t_document_index_allocation (
 doc_id VARCHAR(20) NOT NULL,parse_version BIGINT NOT NULL,owner_key VARCHAR(64) NOT NULL,kb_id VARCHAR(20) NOT NULL,
 scope_id VARCHAR(64) NOT NULL REFERENCES t_index_storage_scope(id),bytes BIGINT NOT NULL CHECK(bytes>=0),
 status VARCHAR(16) NOT NULL CHECK(status IN ('reserved','committed')),PRIMARY KEY(doc_id,parse_version,owner_key)
);
CREATE INDEX idx_allocation_scope ON t_document_index_allocation(scope_id);
CREATE TABLE t_document_enrichment_task (
 id VARCHAR(20) PRIMARY KEY,orchestrator_id VARCHAR(20) NOT NULL,doc_id VARCHAR(20) NOT NULL,kb_id VARCHAR(20) NOT NULL,
 parse_version BIGINT NOT NULL,kind VARCHAR(24) NOT NULL,scope_key VARCHAR(64) NOT NULL,payload JSONB NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'pending' CHECK(status IN ('pending','running','success','failed','cancelled')),
 attempts INTEGER NOT NULL DEFAULT 0,available_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 lease_token VARCHAR(32),lease_until TIMESTAMP,error_message VARCHAR(512),result JSONB,
 create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 UNIQUE(doc_id,parse_version,kind,scope_key)
);
CREATE INDEX idx_enrichment_due ON t_document_enrichment_task(kind,status,available_at,lease_until);
CREATE INDEX idx_enrichment_attempt ON t_document_enrichment_task(doc_id,parse_version,status);
CREATE TABLE t_knowledge_tag(id VARCHAR(20) PRIMARY KEY,kb_id VARCHAR(20) NOT NULL,name VARCHAR(128) NOT NULL,name_key VARCHAR(128) NOT NULL,UNIQUE(kb_id,name_key));
CREATE TABLE t_document_tag(doc_id VARCHAR(20) NOT NULL,tag_id VARCHAR(20) NOT NULL,parse_version BIGINT NOT NULL,PRIMARY KEY(doc_id,tag_id));
CREATE TABLE t_knowledge_graph_node(kb_id VARCHAR(20) NOT NULL,doc_id VARCHAR(20) NOT NULL,chunk_id VARCHAR(20) NOT NULL,name_key VARCHAR(256) NOT NULL,entity_type VARCHAR(128) NOT NULL DEFAULT '',description TEXT NOT NULL DEFAULT '',PRIMARY KEY(kb_id,doc_id,chunk_id,name_key));
CREATE TABLE t_knowledge_graph_relation(kb_id VARCHAR(20) NOT NULL,doc_id VARCHAR(20) NOT NULL,chunk_id VARCHAR(20) NOT NULL,source_key VARCHAR(256) NOT NULL,target_key VARCHAR(256) NOT NULL,description TEXT NOT NULL DEFAULT '',PRIMARY KEY(kb_id,doc_id,chunk_id,source_key,target_key));
CREATE TABLE t_wiki_batch(kb_id VARCHAR(20) PRIMARY KEY,available_at TIMESTAMP NOT NULL,status VARCHAR(16) NOT NULL DEFAULT 'pending',lease_token VARCHAR(32),lease_until TIMESTAMP);
CREATE TABLE t_wiki_ingest_op(id VARCHAR(20) PRIMARY KEY,kb_id VARCHAR(20) NOT NULL,doc_id VARCHAR(20) NOT NULL,parse_version BIGINT NOT NULL,status VARCHAR(16) NOT NULL DEFAULT 'pending',UNIQUE(doc_id,parse_version));
CREATE INDEX idx_wiki_pending ON t_wiki_ingest_op(kb_id,status);
CREATE TABLE t_wiki_page(id VARCHAR(20) PRIMARY KEY,kb_id VARCHAR(20) NOT NULL,slug VARCHAR(128) NOT NULL,title VARCHAR(256) NOT NULL,content TEXT NOT NULL,revision INTEGER NOT NULL DEFAULT 1,dirty BOOLEAN NOT NULL DEFAULT FALSE,create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,UNIQUE(kb_id,slug));
CREATE TABLE t_wiki_page_source(page_id VARCHAR(20) NOT NULL,doc_id VARCHAR(20) NOT NULL,parse_version BIGINT NOT NULL,PRIMARY KEY(page_id,doc_id));
CREATE TABLE t_wiki_page_revision(page_id VARCHAR(20) NOT NULL,revision INTEGER NOT NULL,title VARCHAR(256) NOT NULL,content TEXT NOT NULL,source_refs JSONB NOT NULL,created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(page_id,revision));
ALTER TABLE t_knowledge_document ADD COLUMN processing_config JSONB;
INSERT INTO t_document_index_allocation(doc_id,parse_version,owner_key,kb_id,scope_id,bytes,status)
SELECT c.doc_id,COALESCE(c.parse_version,0),'legacy',c.kb_id,kb.storage_scope_id,
 SUM(octet_length(c.content)+256+CASE WHEN c.chunk_type='parent_text' THEN 0 ELSE 2*octet_length(c.index_content) END+CASE WHEN v.id IS NULL THEN 0 ELSE 3072+octet_length(v.content) END),'committed'
FROM t_knowledge_chunk c JOIN t_knowledge_base kb ON kb.id=c.kb_id LEFT JOIN t_knowledge_vector v ON v.id=c.id WHERE c.deleted=0 GROUP BY c.doc_id,COALESCE(c.parse_version,0),c.kb_id,kb.storage_scope_id;
