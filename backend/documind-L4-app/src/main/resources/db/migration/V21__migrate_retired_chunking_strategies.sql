-- Convert document settings used by future processing. Published chunks and task history remain intact.
WITH old AS (
    SELECT id,
           chunk_strategy,
           CASE WHEN chunk_strategy = 'fixed_size' THEN chunk_config->>'chunkSize'
                ELSE chunk_config->>'targetChars' END AS raw_size,
           CASE WHEN chunk_strategy = 'fixed_size' THEN chunk_config->>'overlapSize'
                ELSE chunk_config->>'overlapChars' END AS raw_overlap
    FROM t_knowledge_document
    WHERE chunk_strategy IN ('fixed_size', 'structure_aware')
), parsed AS (
    SELECT id,
           chunk_strategy,
           CASE WHEN raw_size ~ '^-?[0-9]{1,10}$' THEN raw_size::bigint END AS size,
           CASE WHEN raw_overlap ~ '^-?[0-9]{1,10}$' THEN raw_overlap::bigint END AS overlap
    FROM old
), settings AS (
    SELECT id,
           CASE WHEN size > 0 THEN LEAST(size, 100000)
                WHEN chunk_strategy = 'fixed_size' THEN 512
                ELSE 1400 END AS size,
           CASE WHEN chunk_strategy = 'structure_aware' THEN COALESCE(overlap, 0)
                WHEN size = -1 THEN 80
                ELSE COALESCE(overlap, 128) END AS overlap
    FROM parsed
)
UPDATE t_knowledge_document d
SET chunk_strategy = 'auto',
    chunk_config = jsonb_build_object('chunkSize', settings.size,
                                      'overlapSize', GREATEST(0, LEAST(settings.overlap, settings.size / 2)),
                                      'enableParentChild', false)
FROM settings
WHERE d.id = settings.id;
