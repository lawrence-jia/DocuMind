-- 在停写维护窗口备份后执行；非空的旧维度向量必须先安全重建，不能直接转换。
DO $$
DECLARE
    actual_type text;
BEGIN
    LOCK TABLE t_knowledge_document, t_knowledge_document_chunk_log, t_knowledge_vector IN ACCESS EXCLUSIVE MODE;

    SELECT format_type(atttypid, atttypmod) INTO actual_type
    FROM pg_attribute
    WHERE attrelid = 't_knowledge_vector'::regclass AND attname = 'embedding' AND NOT attisdropped;

    IF actual_type = 'vector(768)' THEN
        RETURN;
    END IF;
    IF actual_type IS DISTINCT FROM 'vector(1536)' THEN
        RAISE EXCEPTION '不支持的向量列类型: %', actual_type;
    END IF;
    IF EXISTS (SELECT 1 FROM t_knowledge_vector) THEN
        RAISE EXCEPTION '旧维度向量表非空；请备份并制定重嵌入方案，禁止直接转换';
    END IF;
    IF EXISTS (SELECT 1 FROM t_knowledge_document_chunk_log WHERE status IN ('pending', 'running')) THEN
        RAISE EXCEPTION '存在未完成的分块任务，请停止任务后重试';
    END IF;

    ALTER TABLE t_knowledge_vector ALTER COLUMN embedding TYPE vector(768);
END $$;
