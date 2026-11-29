-- SAG2 Layer-1 lexical retrieval upgrade:
-- 1) Stopword filtering & CJK bigram/trigram tokenization (eliminates 1-char CJK noise)
-- 2) Field-weighted search_vector (A: title, B: context_header, C: body)
-- 3) Rebuilds GIN index automatically for existing chunks

DROP INDEX IF EXISTS idx_chunk_fts;
ALTER TABLE t_knowledge_chunk DROP COLUMN IF EXISTS search_vector;

CREATE OR REPLACE FUNCTION documind_lexical_text(input_text TEXT) RETURNS TEXT LANGUAGE SQL IMMUTABLE PARALLEL SAFE AS $$
 WITH runs AS (
   SELECT match[1] AS body, ord
   FROM regexp_matches(COALESCE(input_text, ''), '[㐀-䶿一-鿿𠀀-𰀀]+', 'g') WITH ORDINALITY AS r(match, ord)
 ), tokens AS (
   -- Single-character CJK runs keep their 1-gram; multi-character runs emit 2-grams and 3-grams to avoid single-char noise.
   SELECT ord, 1 AS pos, 1 AS width, body AS term
   FROM runs WHERE char_length(body) = 1
   UNION ALL
   SELECT ord, pos, 2 AS width, substr(body, pos, 2) AS term
   FROM runs CROSS JOIN LATERAL generate_series(1, char_length(body) - 1) AS p(pos)
   WHERE char_length(body) >= 2
   UNION ALL
   SELECT ord, pos, 3 AS width, substr(body, pos, 3) AS term
   FROM runs CROSS JOIN LATERAL generate_series(1, char_length(body) - 2) AS p(pos)
   WHERE char_length(body) >= 3
 ), filtered AS (
   SELECT ord, pos, width, term
   FROM tokens
   WHERE term NOT IN (
     '的','了','是','在','和','与','或','哪','什么','哪个','哪些','如何','怎么','为什么','是否',
     '这','那','一个','一种','请','我','你','他','它','吗','呢','吧','地','得'
   )
 )
 SELECT trim(
   regexp_replace(COALESCE(input_text, ''), '[㐀-䶿一-鿿𠀀-𰀀]+', ' ', 'g')
   || ' '
   || COALESCE(string_agg(term, ' ' ORDER BY ord, pos, width), '')
 )
 FROM filtered
$$;

CREATE OR REPLACE FUNCTION documind_keyword_query(input_text TEXT) RETURNS TSQUERY LANGUAGE SQL IMMUTABLE PARALLEL SAFE AS $$
 WITH raw_terms AS (
   SELECT DISTINCT term
   FROM unnest(tsvector_to_array(to_tsvector('simple', documind_lexical_text(input_text)))) AS words(term)
   WHERE char_length(term) > 0
 ), filtered AS (
   SELECT term FROM raw_terms
   WHERE term NOT IN (
     '的','了','是','在','和','与','或','哪','什么','哪个','哪些','如何','怎么','为什么','是否',
     '这','那','一个','一种','请','我','你','他','它','吗','呢','吧','地','得',
     'the','a','an','of','in','on','at','to','for','and','or','is','are','was','were','be',
     'by','with','from','which','what','who','how','when','where','does','do','did','that','this','it','as'
   )
 ), effective AS (
   SELECT term FROM filtered
   UNION ALL
   SELECT term FROM raw_terms WHERE NOT EXISTS (SELECT 1 FROM filtered)
 )
 SELECT COALESCE(string_agg(quote_literal(term), ' | '), '')::tsquery
 FROM (SELECT term FROM effective ORDER BY term LIMIT 80) limited
$$;

ALTER TABLE t_knowledge_chunk ADD COLUMN search_vector TSVECTOR GENERATED ALWAYS AS (
  setweight(to_tsvector('simple', documind_lexical_text(
    CASE WHEN position(E'\n' IN index_content) > 0 THEN split_part(index_content, E'\n', 1) ELSE '' END
  )), 'A') ||
  setweight(to_tsvector('simple', documind_lexical_text(COALESCE(context_header, ''))), 'B') ||
  setweight(to_tsvector('simple', documind_lexical_text(
    COALESCE(NULLIF(context_body, ''), NULLIF(content, ''), index_content)
  )), 'C')
) STORED;

CREATE INDEX idx_chunk_fts ON t_knowledge_chunk USING GIN(search_vector)
  WHERE deleted = 0 AND enabled = 1 AND chunk_type <> 'parent_text';
