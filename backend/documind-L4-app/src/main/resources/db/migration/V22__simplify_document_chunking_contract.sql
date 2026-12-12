UPDATE t_knowledge_document
SET chunk_strategy = 'recursive'
WHERE lower(btrim(chunk_strategy)) = 'legacy';

UPDATE t_knowledge_document_chunk_log
SET chunk_strategy = 'recursive'
WHERE lower(btrim(chunk_strategy)) = 'legacy';

ALTER TABLE t_knowledge_document DROP COLUMN process_mode;
ALTER TABLE t_knowledge_document_chunk_log DROP COLUMN process_mode;
