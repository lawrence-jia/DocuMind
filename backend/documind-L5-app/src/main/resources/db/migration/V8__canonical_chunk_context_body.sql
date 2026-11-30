-- Keep exact source slices while preserving the canonical chunker's generated table context.
ALTER TABLE t_knowledge_chunk ADD COLUMN context_body TEXT NOT NULL DEFAULT '';
COMMENT ON COLUMN t_knowledge_chunk.context_body IS 'WeKnora canonical body with synthetic context; empty when identical to original content. Never used as source offsets.';
