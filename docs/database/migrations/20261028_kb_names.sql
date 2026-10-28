-- 先执行 20261028_kb_task_versions.sql；升级时停止旧版写入。
-- Collection 的全局唯一约束保留，删除后不复用。
BEGIN;
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM t_knowledge_base WHERE deleted = 0
        AND btrim(regexp_replace(name, '[[:space:]]+', ' ', 'g')) = ''
    ) THEN
        RAISE EXCEPTION '存在空白的有效知识库名称，请先调整后重新迁移';
    END IF;
    IF EXISTS (
        SELECT 1 FROM t_knowledge_base WHERE deleted = 0
        GROUP BY btrim(regexp_replace(name, '[[:space:]]+', ' ', 'g')) HAVING count(*) > 1
    ) THEN
        RAISE EXCEPTION '存在规范化后重名的有效知识库，请先调整名称后重新迁移';
    END IF;
END $$;
UPDATE t_knowledge_base
SET name = btrim(regexp_replace(name, '[[:space:]]+', ' ', 'g'))
WHERE name IS DISTINCT FROM btrim(regexp_replace(name, '[[:space:]]+', ' ', 'g'));
CREATE UNIQUE INDEX IF NOT EXISTS uk_kb_active_name
    ON t_knowledge_base ((btrim(regexp_replace(name, '[[:space:]]+', ' ', 'g')))) WHERE deleted = 0;
COMMIT;
