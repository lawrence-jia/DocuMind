package com.documind.kb.dao.mapper;

import com.documind.foundation.database.JooqPgSupport;
import com.documind.kb.service.RetrievalPatchService.EmbeddingInput;
import com.documind.kb.service.RetrievalPatchService.Position;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static com.documind.jooq.Tables.T_KNOWLEDGE_BASE;
import static com.documind.jooq.Tables.T_RETRIEVAL_PATCH;

@Repository
@RequiredArgsConstructor
public class RetrievalPatchMapper {

    private static final short NOT_DELETED = (short) 0;

    private final DSLContext dsl;

    public List<Position> positions(String kb, List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(","));
        List<Object> args = new ArrayList<>();
        args.add(kb);
        args.addAll(ids);
        return dsl.resultQuery(
                        """
                        SELECT c.kb_id,c.doc_id,c.id,c.parse_version,c.start_offset,c.end_offset
                        FROM t_knowledge_chunk c JOIN t_knowledge_document d ON d.id=c.doc_id AND d.kb_id=c.kb_id
                        WHERE c.kb_id=? AND d.deleted=0 AND d.enabled=1 AND c.published AND c.deleted=0 AND c.enabled=1
                          AND c.parse_version=d.published_parse_version
                          AND c.id IN (%s)
                          AND d.lifecycle_status='active'
                          AND (d.effective_from IS NULL OR d.effective_from <= CURRENT_TIMESTAMP)
                          AND (d.effective_to IS NULL OR d.effective_to > CURRENT_TIMESTAMP)
                        ORDER BY c.id
                        """.formatted(placeholders),
                        args.toArray())
                .fetch(r -> new Position(
                        r.get("kb_id", String.class),
                        r.get("doc_id", String.class),
                        r.get("id", String.class),
                        r.get("parse_version", Long.class),
                        r.get("start_offset", Integer.class),
                        r.get("end_offset", Integer.class)));
    }

    public Original original(String kb, String id) {
        return dsl.resultQuery(
                        """
                        SELECT c.id,c.doc_id,c.parse_version AS version,c.content,
                          md5(jsonb_build_array(c.content,c.start_offset,c.end_offset,c.source_locators,c.parent_chunk_id)::text) AS stamp,
                          c.start_offset,c.end_offset,c.chunk_index
                        FROM t_knowledge_chunk c JOIN t_knowledge_document d ON d.id=c.doc_id AND d.kb_id=c.kb_id
                        JOIN t_knowledge_base kb ON kb.id=c.kb_id
                        WHERE c.kb_id=? AND c.id=? AND c.chunk_type='text' AND c.published AND c.enabled=1 AND c.deleted=0
                          AND kb.deleted=0 AND d.deleted=0 AND d.enabled=1 AND d.published_parse_version=c.parse_version
                          AND d.lifecycle_status='active'
                          AND (d.effective_from IS NULL OR d.effective_from <= CURRENT_TIMESTAMP)
                          AND (d.effective_to IS NULL OR d.effective_to > CURRENT_TIMESTAMP)
                        """,
                        kb, id)
                .fetchOne(r -> new Original(
                        r.get("id", String.class),
                        r.get("doc_id", String.class),
                        r.get("version", Long.class),
                        r.get("content", String.class),
                        r.get("stamp", String.class),
                        r.get("start_offset", Integer.class),
                        r.get("end_offset", Integer.class),
                        r.get("chunk_index", Integer.class)));
    }

    public int insert(Patch p) {
        return dsl.insertInto(T_RETRIEVAL_PATCH)
                .set(T_RETRIEVAL_PATCH.ID, p.id())
                .set(T_RETRIEVAL_PATCH.KB_ID, p.kbId())
                .set(T_RETRIEVAL_PATCH.KIND, p.kind())
                .set(T_RETRIEVAL_PATCH.IDENTITY_KEY, p.identityKey())
                .set(T_RETRIEVAL_PATCH.SAMPLE_REF, p.sampleRef())
                .set(T_RETRIEVAL_PATCH.SEARCH_TEXT, p.searchText())
                .set(T_RETRIEVAL_PATCH.TOPIC, p.topic())
                .set(T_RETRIEVAL_PATCH.SECTION_TITLE, p.sectionTitle())
                .onConflict(T_RETRIEVAL_PATCH.KB_ID, T_RETRIEVAL_PATCH.IDENTITY_KEY)
                .doNothing()
                .execute();
    }

    public String findId(String kb, String key) {
        return dsl.select(T_RETRIEVAL_PATCH.ID)
                .from(T_RETRIEVAL_PATCH)
                .where(T_RETRIEVAL_PATCH.KB_ID.eq(kb))
                .and(T_RETRIEVAL_PATCH.IDENTITY_KEY.eq(key))
                .fetchOne(T_RETRIEVAL_PATCH.ID);
    }

    public void insertSource(String patch, int ordinal, Original source, int start, int end) {
        dsl.execute(
                """
                INSERT INTO t_retrieval_patch_source(patch_id,ordinal,doc_id,chunk_id,parse_version,content_stamp,from_cp,to_cp)
                VALUES(?,?,?,?,?,?,?,?)
                """,
                patch, ordinal, source.docId(), source.id(), source.version(), source.stamp(), start, end);
    }

    public String lockBase(String kb) {
        return dsl.select(T_KNOWLEDGE_BASE.ID)
                .from(T_KNOWLEDGE_BASE)
                .where(T_KNOWLEDGE_BASE.ID.eq(kb))
                .and(T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED))
                .forUpdate()
                .fetchOne(T_KNOWLEDGE_BASE.ID);
    }

    public Patch lockPatch(String kb, String id) {
        return dsl.select(
                        T_RETRIEVAL_PATCH.ID,
                        T_RETRIEVAL_PATCH.KB_ID,
                        T_RETRIEVAL_PATCH.KIND,
                        T_RETRIEVAL_PATCH.IDENTITY_KEY,
                        T_RETRIEVAL_PATCH.SAMPLE_REF,
                        T_RETRIEVAL_PATCH.SEARCH_TEXT,
                        T_RETRIEVAL_PATCH.TOPIC,
                        T_RETRIEVAL_PATCH.SECTION_TITLE,
                        T_RETRIEVAL_PATCH.STATUS)
                .from(T_RETRIEVAL_PATCH)
                .where(T_RETRIEVAL_PATCH.KB_ID.eq(kb))
                .and(T_RETRIEVAL_PATCH.ID.eq(id))
                .forUpdate()
                .fetchOne(r -> new Patch(
                        r.get(T_RETRIEVAL_PATCH.ID),
                        r.get(T_RETRIEVAL_PATCH.KB_ID),
                        r.get(T_RETRIEVAL_PATCH.KIND),
                        r.get(T_RETRIEVAL_PATCH.IDENTITY_KEY),
                        r.get(T_RETRIEVAL_PATCH.SAMPLE_REF),
                        r.get(T_RETRIEVAL_PATCH.SEARCH_TEXT),
                        r.get(T_RETRIEVAL_PATCH.TOPIC),
                        r.get(T_RETRIEVAL_PATCH.SECTION_TITLE),
                        r.get(T_RETRIEVAL_PATCH.STATUS)));
    }

    public boolean pageDirty(String id) {
        Boolean res = dsl.resultQuery(
                        """
                        SELECT EXISTS(SELECT 1 FROM t_retrieval_patch p JOIN t_wiki_page w ON w.id=p.wiki_page_id
                                      WHERE p.id=? AND (w.dirty OR w.revision IS DISTINCT FROM p.wiki_revision))
                        """,
                        id)
                .fetchOne(0, Boolean.class);
        return Boolean.TRUE.equals(res);
    }

    public boolean current(String id) {
        Boolean res = dsl.resultQuery("SELECT EXISTS(SELECT 1 FROM v_retrieval_current_patch WHERE id=?)", id)
                .fetchOne(0, Boolean.class);
        return Boolean.TRUE.equals(res);
    }

    public int countActiveMemoryForSource(String id) {
        Integer count = dsl.resultQuery(
                        """
                        SELECT count(*) FROM t_retrieval_patch_source target
                        JOIN t_retrieval_patch_source source ON source.doc_id=target.doc_id AND source.chunk_id=target.chunk_id
                            AND source.parse_version=target.parse_version
                        JOIN v_retrieval_current_patch p ON p.id=source.patch_id
                        WHERE target.patch_id=? AND p.kind='question' AND p.status='active' AND p.sample_ref LIKE 'erm/%'
                        """,
                        id)
                .fetchOne(0, Integer.class);
        return count == null ? 0 : count;
    }

    public void setStatus(String id, String status) {
        dsl.update(T_RETRIEVAL_PATCH)
                .set(T_RETRIEVAL_PATCH.STATUS, status)
                .where(T_RETRIEVAL_PATCH.ID.eq(id))
                .execute();
    }

    public String lockPage(String kb, String topic, String newId) {
        return dsl.resultQuery(
                        """
                        INSERT INTO t_wiki_page(id,kb_id,slug,title,content) VALUES(?,?,'feedback/' || ?,?,'')
                        ON CONFLICT(kb_id,slug) DO UPDATE SET slug=excluded.slug RETURNING id
                        """,
                        newId, kb, topic, topic)
                .fetchOne(0, String.class);
    }

    public void retireSection(Patch patch) {
        dsl.update(T_RETRIEVAL_PATCH)
                .set(T_RETRIEVAL_PATCH.STATUS, "withdrawn")
                .where(T_RETRIEVAL_PATCH.KB_ID.eq(patch.kbId()))
                .and(T_RETRIEVAL_PATCH.TOPIC.eq(patch.topic()))
                .and(T_RETRIEVAL_PATCH.SECTION_TITLE.eq(patch.sectionTitle()))
                .and(T_RETRIEVAL_PATCH.KIND.eq("wiki"))
                .and(T_RETRIEVAL_PATCH.STATUS.eq("active"))
                .and(T_RETRIEVAL_PATCH.ID.ne(patch.id()))
                .execute();
    }

    public void rebuildPage(String kb, String topic, String page) {
        dsl.execute(
                """
                UPDATE t_wiki_page w SET revision=revision+1,dirty=false,update_time=CURRENT_TIMESTAMP,
                  content=coalesce((SELECT string_agg('## ' || p.section_title || E'\\n' || entry.body,E'\\n\\n' ORDER BY p.section_title)
                    FROM v_retrieval_current_patch p
                    CROSS JOIN LATERAL (SELECT string_agg(s.excerpt,E'\\n' ORDER BY s.ordinal) AS body
                      FROM v_retrieval_patch_source s WHERE s.patch_id=p.id) entry
                    WHERE p.kb_id=? AND p.topic=? AND p.kind='wiki' AND p.status='active'),'')
                WHERE w.id=?
                """,
                kb, topic, page);
    }

    public void linkRevision(String page) {
        dsl.execute(
                """
                UPDATE t_retrieval_patch p SET wiki_page_id=w.id,wiki_revision=w.revision FROM t_wiki_page w
                WHERE w.id=? AND w.kb_id=p.kb_id AND w.slug='feedback/' || p.topic AND p.kind='wiki' AND p.status='active'
                  AND EXISTS(SELECT 1 FROM v_retrieval_current_patch v WHERE v.id=p.id)
                """,
                page);
    }

    public void clearSources(String page) {
        dsl.execute("DELETE FROM t_wiki_page_source WHERE page_id=?", page);
    }

    public void writeSources(String page) {
        dsl.execute(
                """
                INSERT INTO t_wiki_page_source(page_id,doc_id,parse_version)
                SELECT DISTINCT w.id,s.doc_id,s.parse_version FROM t_wiki_page w JOIN v_retrieval_current_patch p
                  ON p.wiki_page_id=w.id AND p.wiki_revision=w.revision AND p.status='active'
                JOIN v_retrieval_patch_source s ON s.patch_id=p.id WHERE w.id=?
                """,
                page);
    }

    public void saveRevision(String page) {
        dsl.execute(
                """
                INSERT INTO t_wiki_page_revision(page_id,revision,title,content,source_refs)
                SELECT w.id,w.revision,w.title,w.content,coalesce((SELECT jsonb_agg(jsonb_build_object(
                  'section',p.section_title,'docId',s.doc_id,'version',s.parse_version,'chunkId',s.chunk_id,
                  'fromCp',s.from_cp,'toCp',s.to_cp) ORDER BY p.id,s.ordinal) FROM t_retrieval_patch p
                  JOIN v_retrieval_patch_source s ON s.patch_id=p.id
                  WHERE p.wiki_page_id=w.id AND p.wiki_revision=w.revision AND p.status='active'),'[]'::jsonb)
                FROM t_wiki_page w WHERE w.id=?
                """,
                page);
    }

    public EmbeddingInput embeddingInput(String kb, String id) {
        return dsl.resultQuery(
                        """
                        SELECT p.search_text,kb.embedding_model,s.doc_id,s.parse_version
                        FROM v_retrieval_current_patch p JOIN t_knowledge_base kb ON p.kb_id=kb.id
                        JOIN t_retrieval_patch_source s ON s.patch_id=p.id AND s.ordinal=0
                        WHERE kb.id=? AND kb.vector_enabled AND p.id=? AND p.kind='interval' AND p.status='draft'
                        """,
                        kb, id)
                .fetchOne(r -> new EmbeddingInput(
                        r.get("search_text", String.class),
                        r.get("embedding_model", String.class),
                        r.get("doc_id", String.class),
                        r.get("parse_version", Long.class)));
    }

    public int saveVector(String kb, String id, String model, String vector) {
        return dsl.execute(
                """
                UPDATE t_retrieval_patch p SET embedding=CAST(? AS vector),embedding_model=?
                FROM t_knowledge_base kb WHERE kb.id=? AND kb.id=p.kb_id AND kb.vector_enabled
                  AND kb.embedding_model=? AND p.id=? AND p.status='draft' AND p.kind='interval'
                  AND EXISTS(SELECT 1 FROM v_retrieval_current_patch v WHERE v.id=p.id)
                """,
                vector, model, kb, model, id);
    }

    public List<String> validIds(String kb, List<String> ids, String draft, OffsetDateTime asOf) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(","));
        List<Object> args = new ArrayList<>();
        args.add(JooqPgSupport.timestamptz(asOf));
        args.add(kb);
        args.addAll(ids);
        args.add(draft);
        return dsl.resultQuery(
                        """
                        SELECT p.id FROM documind_current_retrieval_patch_at(?::timestamptz) p WHERE p.kb_id=?
                        AND p.id IN (%s)
                        AND (p.status='active' OR (p.status='draft' AND p.id=CAST(? AS varchar)))
                        AND (p.kind<>'wiki' OR p.status='draft' OR EXISTS(SELECT 1 FROM t_wiki_page w
                          WHERE w.id=p.wiki_page_id AND w.kb_id=p.kb_id AND NOT w.dirty AND w.revision=p.wiki_revision))
                        """.formatted(placeholders),
                        args.toArray())
                .fetch(0, String.class);
    }

    public List<Row> searchIntervals(
            String kb, String model, String vector, double maxDistance, String draft, int limit, OffsetDateTime asOf) {
        return dsl.resultQuery(
                        """
                        WITH ranked AS MATERIALIZED (
                          SELECT p.id,p.kind,1-(p.embedding <=> CAST(? AS vector)) AS score
                          FROM documind_current_retrieval_patch_at(?::timestamptz) p JOIN t_knowledge_base kb ON kb.id=p.kb_id
                          WHERE kb.id=? AND kb.vector_enabled AND kb.deleted=0 AND kb.embedding_model=?
                            AND p.embedding_model=? AND p.kind='interval'
                            AND (p.status='active' OR (p.status='draft' AND p.id=CAST(? AS varchar)))
                            AND (p.embedding <=> CAST(? AS vector)) <= ?
                          ORDER BY p.embedding <=> CAST(? AS vector),p.id LIMIT ?
                        )
                        SELECT r.id,r.kind,s.chunk_id,s.doc_id,s.kb_id,s.doc_name,s.file_type,s.excerpt,
                          s.start_offset,s.from_cp,s.to_cp,s.parse_version,s.source_locators::text,r.score::double precision,
                          s.authority_tier,s.version_label,s.effective_from,s.effective_to
                        FROM ranked r JOIN documind_retrieval_patch_source_at(?::timestamptz) s ON s.patch_id=r.id ORDER BY r.score DESC,r.id,s.ordinal
                        """,
                        vector, JooqPgSupport.timestamptz(asOf), kb, model, model, draft, vector, maxDistance, vector, limit, JooqPgSupport.timestamptz(asOf))
                .fetch(this::toRow);
    }

    public List<Row> search(
            String kb, String query, List<String> kinds, String draft, int limit, OffsetDateTime asOf) {
        if (kinds == null || kinds.isEmpty()) {
            return List.of();
        }
        String kindPlaceholders = kinds.stream().map(k -> "?").collect(Collectors.joining(","));
        List<Object> args = new ArrayList<>();
        args.add(query);
        args.add(JooqPgSupport.timestamptz(asOf));
        args.add(kb);
        args.addAll(kinds);
        args.add(draft);
        args.add(query);
        args.add(limit);
        args.add(JooqPgSupport.timestamptz(asOf));
        return dsl.resultQuery(
                        """
                        WITH ranked AS MATERIALIZED (
                          SELECT p.id,p.kind,ts_rank_cd(p.search_vector,documind_keyword_query(?)) AS score
                          FROM documind_current_retrieval_patch_at(?::timestamptz) p JOIN t_knowledge_base kb ON kb.id=p.kb_id AND kb.keyword_enabled AND kb.deleted=0
                          WHERE p.kb_id=? AND p.kind IN (%s)
                            AND (p.status='active' OR (p.status='draft' AND p.id=CAST(? AS varchar)))
                            AND (p.kind<>'wiki' OR p.status='draft' OR EXISTS(SELECT 1 FROM t_wiki_page w
                              WHERE w.id=p.wiki_page_id AND w.kb_id=p.kb_id AND NOT w.dirty AND w.revision=p.wiki_revision))
                            AND p.search_vector @@ documind_keyword_query(?)
                          ORDER BY score DESC,p.id LIMIT ?
                        )
                        SELECT r.id,r.kind,s.chunk_id,s.doc_id,s.kb_id,s.doc_name,s.file_type,s.excerpt,
                          s.start_offset,s.from_cp,s.to_cp,s.parse_version,s.source_locators::text,r.score::double precision,
                          s.authority_tier,s.version_label,s.effective_from,s.effective_to
                        FROM ranked r JOIN documind_retrieval_patch_source_at(?::timestamptz) s ON s.patch_id=r.id ORDER BY r.score DESC,r.id,s.ordinal
                        """.formatted(kindPlaceholders),
                        args.toArray())
                .fetch(this::toRow);
    }

    private Row toRow(org.jooq.Record r) {
        return new Row(
                r.get("id", String.class),
                r.get("kind", String.class),
                r.get("chunk_id", String.class),
                r.get("doc_id", String.class),
                r.get("kb_id", String.class),
                r.get("doc_name", String.class),
                r.get("file_type", String.class),
                r.get("excerpt", String.class),
                r.get("start_offset", Integer.class),
                r.get("from_cp", Integer.class),
                r.get("to_cp", Integer.class),
                r.get("parse_version", Long.class),
                r.get("source_locators", String.class),
                r.get("score", Double.class),
                r.get("authority_tier", Integer.class),
                r.get("version_label", String.class),
                r.get("effective_from", OffsetDateTime.class),
                r.get("effective_to", OffsetDateTime.class));
    }

    public record Original(
            String id,
            String docId,
            long version,
            String content,
            String stamp,
            Integer startOffset,
            Integer endOffset,
            int chunkIndex) {}

    public record Patch(
            String id,
            String kbId,
            String kind,
            String identityKey,
            String sampleRef,
            String searchText,
            String topic,
            String sectionTitle,
            String status) {}

    public record Row(
            String patchId,
            String kind,
            String chunkId,
            String docId,
            String kbId,
            String docName,
            String fileType,
            String excerpt,
            Integer startOffset,
            int fromCp,
            int toCp,
            long version,
            String locators,
            double score,
            Integer authorityTier,
            String versionLabel,
            OffsetDateTime effectiveFrom,
            OffsetDateTime effectiveTo) {}
}
