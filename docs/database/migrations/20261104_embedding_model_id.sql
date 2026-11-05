-- 仅用于旧 ID 对应 snowflake-arctic-embed:m-long 且已生成 768 维向量的环境。
DO $$
BEGIN
    LOCK TABLE t_knowledge_base, t_knowledge_document, t_knowledge_document_chunk_log, t_knowledge_vector IN ACCESS EXCLUSIVE MODE;
    IF NOT EXISTS (
        SELECT 1 FROM pg_attribute WHERE attrelid = 't_knowledge_vector'::regclass
          AND attname = 'embedding' AND NOT attisdropped
          AND format_type(atttypid, atttypmod) = 'vector(768)'
    ) THEN
        RAISE EXCEPTION '向量列不是 vector(768)，请先完成维度迁移';
    END IF;
    IF EXISTS (SELECT 1 FROM t_knowledge_document_chunk_log WHERE status IN ('pending', 'running')) THEN
        RAISE EXCEPTION '存在未完成的分块任务，请停止任务后重试';
    END IF;
    UPDATE t_knowledge_base SET embedding_model = 'snowflake-arctic-embed-768'
    WHERE embedding_model = 'snowflake-arctic-embed-1536';
END $$;
