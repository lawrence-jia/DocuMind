-- V15 already normalizes older published chunks. Only existing V15–V17 schemas
-- need this preparation for V18's non-null eligibility backfill.
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema()
          AND table_name = 't_knowledge_document'
          AND column_name = 'published_parse_version'
    ) AND NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema()
          AND table_name = 't_knowledge_chunk'
          AND column_name = 'serving_eligible'
    ) THEN
        -- These rows could not match the published version before V18 either.
        UPDATE t_knowledge_chunk c
        SET published = FALSE
        FROM t_knowledge_document d
        WHERE c.doc_id = d.id
          AND c.kb_id = d.kb_id
          AND c.published
          AND c.parse_version IS NULL;
    END IF;
END;
$$;
