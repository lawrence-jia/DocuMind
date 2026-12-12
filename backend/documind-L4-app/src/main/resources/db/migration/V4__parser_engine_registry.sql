-- Replace retired parser choices without changing historical extraction artifacts.
UPDATE t_knowledge_document
SET parser_engine = 'auto', parser_config = jsonb_set(parser_config, '{ocr_mode}', '"auto"'::jsonb)
WHERE parser_engine = 'tika';
UPDATE t_knowledge_document SET parser_engine = 'builtin' WHERE parser_engine = 'markitdown';
COMMENT ON COLUMN t_knowledge_document.parser_engine IS 'auto 路由，或 simple / builtin / enhanced 引擎';
