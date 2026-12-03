-- Project document governance metadata onto chunk and vector rows for in-index pre-filtering,
-- rebuild ParadeDB BM25 index with governance columns, and replace global HNSW with a partial HNSW index.

ALTER TABLE t_knowledge_chunk
    ADD COLUMN IF NOT EXISTS serving_eligible BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS doc_effective_from_bound TIMESTAMPTZ NOT NULL DEFAULT '0001-01-01 00:00:00+00',
    ADD COLUMN IF NOT EXISTS doc_effective_to_bound TIMESTAMPTZ NOT NULL DEFAULT '9999-12-31 23:59:59+00';

ALTER TABLE t_knowledge_vector
    ADD COLUMN IF NOT EXISTS serving_eligible BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS doc_effective_from_bound TIMESTAMPTZ NOT NULL DEFAULT '0001-01-01 00:00:00+00',
    ADD COLUMN IF NOT EXISTS doc_effective_to_bound TIMESTAMPTZ NOT NULL DEFAULT '9999-12-31 23:59:59+00';

-- Drop obsolete indexes BEFORE backfilling ~200k rows so PostgreSQL does not maintain them during UPDATE.
DROP INDEX IF EXISTS idx_chunk_bm25;
DROP INDEX IF EXISTS idx_kv_embedding;

-- Backfill existing chunk rows from their owning document.
UPDATE t_knowledge_chunk c
SET serving_eligible = (
        d.deleted = 0
        AND d.enabled = 1
        AND d.lifecycle_status = 'active'
        AND c.deleted = 0
        AND c.enabled = 1
        AND c.published = TRUE
        AND c.parse_version = d.published_parse_version
        AND c.chunk_type <> 'parent_text'
    ),
    doc_effective_from_bound = COALESCE(d.effective_from, '0001-01-01 00:00:00+00'::timestamptz),
    doc_effective_to_bound = COALESCE(d.effective_to, '9999-12-31 23:59:59+00'::timestamptz)
FROM t_knowledge_document d
WHERE d.id = c.doc_id
  AND d.kb_id = c.kb_id;

-- Backfill existing vector rows from their corresponding chunk.
UPDATE t_knowledge_vector v
SET serving_eligible = c.serving_eligible,
    doc_effective_from_bound = c.doc_effective_from_bound,
    doc_effective_to_bound = c.doc_effective_to_bound
FROM t_knowledge_chunk c
WHERE c.id = v.id;

-- Keep chunk governance projection synchronized on chunk insert/update.
CREATE OR REPLACE FUNCTION documind_sync_chunk_governance()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    doc_rec RECORD;
BEGIN
    SELECT deleted, enabled, lifecycle_status, effective_from, effective_to, published_parse_version
    INTO doc_rec
    FROM t_knowledge_document
    WHERE id = NEW.doc_id
      AND kb_id = NEW.kb_id;

    IF FOUND THEN
        NEW.serving_eligible := (
            doc_rec.deleted = 0
            AND doc_rec.enabled = 1
            AND doc_rec.lifecycle_status = 'active'
            AND NEW.deleted = 0
            AND NEW.enabled = 1
            AND NEW.published = TRUE
            AND NEW.parse_version = doc_rec.published_parse_version
            AND NEW.chunk_type <> 'parent_text'
        );
        NEW.doc_effective_from_bound := COALESCE(doc_rec.effective_from, '0001-01-01 00:00:00+00'::timestamptz);
        NEW.doc_effective_to_bound := COALESCE(doc_rec.effective_to, '9999-12-31 23:59:59+00'::timestamptz);
    ELSE
        NEW.serving_eligible := FALSE;
        NEW.doc_effective_from_bound := '0001-01-01 00:00:00+00'::timestamptz;
        NEW.doc_effective_to_bound := '9999-12-31 23:59:59+00'::timestamptz;
    END IF;
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_chunk_sync_governance ON t_knowledge_chunk;
CREATE TRIGGER trg_chunk_sync_governance
    BEFORE INSERT OR UPDATE OF doc_id, kb_id, deleted, enabled, published, parse_version, chunk_type
    ON t_knowledge_chunk
    FOR EACH ROW
    EXECUTE FUNCTION documind_sync_chunk_governance();

-- Propagate document governance/publication updates down to chunks (only when projected values change).
CREATE OR REPLACE FUNCTION documind_propagate_doc_governance()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    v_from TIMESTAMPTZ := COALESCE(NEW.effective_from, '0001-01-01 00:00:00+00'::timestamptz);
    v_to TIMESTAMPTZ := COALESCE(NEW.effective_to, '9999-12-31 23:59:59+00'::timestamptz);
    v_doc_active BOOLEAN := (NEW.deleted = 0 AND NEW.enabled = 1 AND NEW.lifecycle_status = 'active');
BEGIN
    UPDATE t_knowledge_chunk c
    SET serving_eligible = (
            v_doc_active
            AND c.deleted = 0
            AND c.enabled = 1
            AND c.published = TRUE
            AND c.parse_version = NEW.published_parse_version
            AND c.chunk_type <> 'parent_text'
        ),
        doc_effective_from_bound = v_from,
        doc_effective_to_bound = v_to
    WHERE c.doc_id = NEW.id
      AND c.kb_id = NEW.kb_id
      AND (
          c.serving_eligible IS DISTINCT FROM (
              v_doc_active
              AND c.deleted = 0
              AND c.enabled = 1
              AND c.published = TRUE
              AND c.parse_version = NEW.published_parse_version
              AND c.chunk_type <> 'parent_text'
          )
          OR c.doc_effective_from_bound IS DISTINCT FROM v_from
          OR c.doc_effective_to_bound IS DISTINCT FROM v_to
      );
    RETURN NULL;
END;
$$;

DROP TRIGGER IF EXISTS trg_document_propagate_governance ON t_knowledge_document;
CREATE TRIGGER trg_document_propagate_governance
    AFTER UPDATE OF deleted, enabled, lifecycle_status, effective_from, effective_to, published_parse_version
    ON t_knowledge_document
    FOR EACH ROW
    EXECUTE FUNCTION documind_propagate_doc_governance();

-- Keep vector governance projection synchronized on vector insert/update.
CREATE OR REPLACE FUNCTION documind_sync_vector_governance()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    chunk_rec RECORD;
BEGIN
    SELECT serving_eligible, doc_effective_from_bound, doc_effective_to_bound
    INTO chunk_rec
    FROM t_knowledge_chunk
    WHERE id = NEW.id;

    IF FOUND THEN
        NEW.serving_eligible := chunk_rec.serving_eligible;
        NEW.doc_effective_from_bound := chunk_rec.doc_effective_from_bound;
        NEW.doc_effective_to_bound := chunk_rec.doc_effective_to_bound;
    ELSE
        NEW.serving_eligible := FALSE;
        NEW.doc_effective_from_bound := '0001-01-01 00:00:00+00'::timestamptz;
        NEW.doc_effective_to_bound := '9999-12-31 23:59:59+00'::timestamptz;
    END IF;
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_vector_sync_governance ON t_knowledge_vector;
CREATE TRIGGER trg_vector_sync_governance
    BEFORE INSERT OR UPDATE OF id, collection_name, metadata
    ON t_knowledge_vector
    FOR EACH ROW
    EXECUTE FUNCTION documind_sync_vector_governance();

-- Propagate chunk governance projection changes to t_knowledge_vector.
CREATE OR REPLACE FUNCTION documind_propagate_chunk_governance_to_vector()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    UPDATE t_knowledge_vector v
    SET serving_eligible = NEW.serving_eligible,
        doc_effective_from_bound = NEW.doc_effective_from_bound,
        doc_effective_to_bound = NEW.doc_effective_to_bound
    WHERE v.id = NEW.id
      AND (
          v.serving_eligible IS DISTINCT FROM NEW.serving_eligible
          OR v.doc_effective_from_bound IS DISTINCT FROM NEW.doc_effective_from_bound
          OR v.doc_effective_to_bound IS DISTINCT FROM NEW.doc_effective_to_bound
      );
    RETURN NULL;
END;
$$;

DROP TRIGGER IF EXISTS trg_chunk_propagate_governance_to_vector ON t_knowledge_chunk;
CREATE TRIGGER trg_chunk_propagate_governance_to_vector
    AFTER INSERT OR UPDATE OF serving_eligible, doc_effective_from_bound, doc_effective_to_bound
    ON t_knowledge_chunk
    FOR EACH ROW
    EXECUTE FUNCTION documind_propagate_chunk_governance_to_vector();

-- Rebuild ParadeDB pg_search BM25 index to include projected governance columns for in-index pre-filtering.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_available_extensions WHERE name = 'pg_search') THEN
        CREATE EXTENSION IF NOT EXISTS pg_search;
        CREATE INDEX idx_chunk_bm25 ON t_knowledge_chunk
        USING bm25 (
            id,
            kb_id,
            serving_eligible,
            doc_effective_from_bound,
            doc_effective_to_bound,
            (index_content::pdb.icu),
            (context_header::pdb.icu),
            (content::pdb.icu)
        );
    END IF;
END $$;

-- Create partial HNSW index covering serving-eligible rows only.
SET LOCAL max_parallel_maintenance_workers = 0;
SET LOCAL maintenance_work_mem = '256MB';
CREATE INDEX IF NOT EXISTS idx_kv_embedding_serving
    ON t_knowledge_vector USING hnsw (embedding vector_cosine_ops)
    WHERE serving_eligible = TRUE AND embedding IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_kv_collection_serving_window
    ON t_knowledge_vector (collection_name, doc_effective_from_bound, doc_effective_to_bound)
    WHERE serving_eligible = TRUE AND embedding IS NOT NULL;
