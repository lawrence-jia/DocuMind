-- Enable ParadeDB pg_search BM25 index on t_knowledge_chunk when pg_search is available.
-- Safe no-op on standard PostgreSQL instances without pg_search (app automatically falls back to GIN tsvector).
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_available_extensions WHERE name = 'pg_search') THEN
        CREATE EXTENSION IF NOT EXISTS pg_search;
        IF to_regclass('public.idx_chunk_bm25') IS NULL THEN
            CREATE INDEX idx_chunk_bm25 ON t_knowledge_chunk
            USING bm25 (
                id,
                kb_id,
                (index_content::pdb.icu),
                (context_header::pdb.icu),
                (content::pdb.icu)
            );
        END IF;
    END IF;
END $$;
