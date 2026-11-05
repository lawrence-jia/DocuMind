-- Optional cleanup for the superseded custom graph snapshot implementation.
-- New Ragent-style integration does not require this table or these triggers.
-- Run only if the previous snapshot migration was applied; no LightRAG/Neo4j data is deleted.
BEGIN;

DROP TRIGGER IF EXISTS trg_documind_graph_chunk ON t_knowledge_chunk;
DROP TRIGGER IF EXISTS trg_documind_graph_document ON t_knowledge_document;
DROP TRIGGER IF EXISTS trg_documind_graph_base ON t_knowledge_base;
DROP FUNCTION IF EXISTS documind_graph_chunk_dirty();
DROP FUNCTION IF EXISTS documind_graph_document_dirty();
DROP FUNCTION IF EXISTS documind_graph_base_dirty();
DROP FUNCTION IF EXISTS documind_graph_dirty(VARCHAR);
DROP TABLE IF EXISTS t_knowledge_graph_sync;

COMMIT;
