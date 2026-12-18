-- Vector spaces cannot be converted by padding. Never discard another installation's embeddings.
LOCK TABLE t_knowledge_vector, t_retrieval_patch IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM t_knowledge_vector WHERE embedding IS NOT NULL)
       OR EXISTS (SELECT 1 FROM t_retrieval_patch WHERE embedding IS NOT NULL) THEN
        RAISE EXCEPTION 'BGE-M3 requires new 1024-dimensional embeddings. Back up and retire the old indexes before migrating.';
    END IF;
END $$;

ALTER TABLE t_knowledge_vector ALTER COLUMN embedding TYPE vector(1024);
DROP VIEW v_retrieval_current_patch;
ALTER TABLE t_retrieval_patch ALTER COLUMN embedding TYPE vector(1024);
CREATE VIEW v_retrieval_current_patch AS
SELECT * FROM documind_current_retrieval_patch_at(CURRENT_TIMESTAMP);
