-- A chunk with no parse version never matches its document's published version.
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
        ) IS TRUE;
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
        ) IS TRUE,
        doc_effective_from_bound = v_from,
        doc_effective_to_bound = v_to
    WHERE c.doc_id = NEW.id
      AND c.kb_id = NEW.kb_id
      AND (
          c.serving_eligible IS DISTINCT FROM ((
              v_doc_active
              AND c.deleted = 0
              AND c.enabled = 1
              AND c.published = TRUE
              AND c.parse_version = NEW.published_parse_version
              AND c.chunk_type <> 'parent_text'
          ) IS TRUE)
          OR c.doc_effective_from_bound IS DISTINCT FROM v_from
          OR c.doc_effective_to_bound IS DISTINCT FROM v_to
      );
    RETURN NULL;
END;
$$;

-- UPDATE OF only sees columns named in the UPDATE, so it misses changes made by
-- the chunk's BEFORE trigger. Compare the final projection instead.
DROP TRIGGER trg_chunk_propagate_governance_to_vector ON t_knowledge_chunk;
CREATE TRIGGER trg_chunk_insert_propagate_governance_to_vector
    AFTER INSERT ON t_knowledge_chunk
    FOR EACH ROW
    EXECUTE FUNCTION documind_propagate_chunk_governance_to_vector();

CREATE TRIGGER trg_chunk_propagate_governance_to_vector
    AFTER UPDATE ON t_knowledge_chunk
    FOR EACH ROW
    WHEN (ROW(OLD.serving_eligible, OLD.doc_effective_from_bound, OLD.doc_effective_to_bound)
          IS DISTINCT FROM
          ROW(NEW.serving_eligible, NEW.doc_effective_from_bound, NEW.doc_effective_to_bound))
    EXECUTE FUNCTION documind_propagate_chunk_governance_to_vector();

-- Repair stale vector projections left by the V18 trigger.
UPDATE t_knowledge_vector v
SET serving_eligible = c.serving_eligible,
    doc_effective_from_bound = c.doc_effective_from_bound,
    doc_effective_to_bound = c.doc_effective_to_bound
FROM t_knowledge_chunk c
WHERE v.id = c.id
  AND ROW(v.serving_eligible, v.doc_effective_from_bound, v.doc_effective_to_bound)
      IS DISTINCT FROM
      ROW(c.serving_eligible, c.doc_effective_from_bound, c.doc_effective_to_bound);
