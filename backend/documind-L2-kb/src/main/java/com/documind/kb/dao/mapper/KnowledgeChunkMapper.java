package com.documind.kb.dao.mapper;

import com.documind.foundation.database.IdGenerator;
import com.documind.foundation.database.JooqPgSupport;
import com.documind.foundation.database.PageResult;
import com.documind.jooq.tables.records.TKnowledgeChunkRecord;
import com.documind.kb.dao.entity.KnowledgeChunkDO;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static com.documind.jooq.Tables.T_KNOWLEDGE_CHUNK;

/**
 * 知识库切片 Mapper（jOOQ 实现）
 */
@Repository
@RequiredArgsConstructor
public class KnowledgeChunkMapper {

    private static final short NOT_DELETED = (short) 0;
    private static final short DELETED = (short) 1;

    private static final String SCOPE_JOIN = """
            FROM t_knowledge_chunk c
            JOIN t_knowledge_document d ON d.id=c.doc_id AND d.kb_id=c.kb_id
            JOIN t_knowledge_base kb ON kb.id=d.kb_id
            """;

    private static final String GOVERNANCE_FILTER = """
            d.lifecycle_status='active'
            AND (d.effective_from IS NULL OR d.effective_from <= ?::timestamptz)
            AND (d.effective_to IS NULL OR d.effective_to > ?::timestamptz)
            """;

    private static final String GOVERNANCE_COLUMNS =
            "d.authority_tier, d.version_label, d.effective_from, d.effective_to, d.published_parse_version";

    private static final String ELIGIBLE_FILTER = """
             kb.collection_name=? AND kb.deleted=0 AND d.deleted=0 AND d.enabled=1
            AND d.lifecycle_status='active'
            AND (d.effective_from IS NULL OR d.effective_from <= ?::timestamptz)
            AND (d.effective_to IS NULL OR d.effective_to > ?::timestamptz)
            AND c.deleted=0 AND c.enabled=1 AND c.published=TRUE AND c.parse_version=d.published_parse_version
            AND (c.parent_chunk_id IS NULL OR EXISTS(
              SELECT 1 FROM t_knowledge_chunk p WHERE p.id=c.parent_chunk_id AND p.doc_id=c.doc_id AND p.kb_id=c.kb_id AND p.deleted=0 AND p.enabled=1 AND p.published=TRUE AND p.parse_version=c.parse_version
              AND (p.parent_chunk_id IS NULL OR EXISTS(SELECT 1 FROM t_knowledge_chunk gp WHERE gp.id=p.parent_chunk_id AND gp.doc_id=p.doc_id AND gp.kb_id=p.kb_id AND gp.deleted=0 AND gp.enabled=1 AND gp.published=TRUE AND gp.parse_version=c.parse_version))))
            """;

    private static final String DISPLAY_CONTENT =
            "CASE WHEN c.context_header <> '' THEN c.context_header || E'\\n\\n' || COALESCE(NULLIF(c.context_body,''),c.content) ELSE COALESCE(NULLIF(c.context_body,''),c.content) END";

    private final DSLContext dsl;

    // -------------------------------------------------------------------------
    // CRUD & Serving Chunk Queries
    // -------------------------------------------------------------------------

    public KnowledgeChunkDO selectById(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_CHUNK)
                .where(T_KNOWLEDGE_CHUNK.ID.eq(id))
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .fetchOne(this::toDO);
    }

    public KnowledgeChunkDO findServingChunk(String docId, String chunkId, long parseVersion) {
        return dsl.selectFrom(T_KNOWLEDGE_CHUNK)
                .where(T_KNOWLEDGE_CHUNK.DOC_ID.eq(docId))
                .and(T_KNOWLEDGE_CHUNK.ID.eq(chunkId))
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .and(T_KNOWLEDGE_CHUNK.PUBLISHED.isTrue())
                .and(T_KNOWLEDGE_CHUNK.PARSE_VERSION.eq(parseVersion))
                .fetchOne(this::toDO);
    }

    public KnowledgeChunkDO findServingChunkForUpdate(String docId, String chunkId, long parseVersion) {
        return dsl.selectFrom(T_KNOWLEDGE_CHUNK)
                .where(T_KNOWLEDGE_CHUNK.DOC_ID.eq(docId))
                .and(T_KNOWLEDGE_CHUNK.ID.eq(chunkId))
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .and(T_KNOWLEDGE_CHUNK.PUBLISHED.isTrue())
                .and(T_KNOWLEDGE_CHUNK.PARSE_VERSION.eq(parseVersion))
                .forUpdate()
                .fetchOne(this::toDO);
    }

    public boolean existsServingChunkIndex(String docId, long parseVersion, int chunkIndex) {
        return dsl.fetchExists(
                dsl.selectOne()
                        .from(T_KNOWLEDGE_CHUNK)
                        .where(T_KNOWLEDGE_CHUNK.DOC_ID.eq(docId))
                        .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                        .and(T_KNOWLEDGE_CHUNK.PUBLISHED.isTrue())
                        .and(T_KNOWLEDGE_CHUNK.PARSE_VERSION.eq(parseVersion))
                        .and(T_KNOWLEDGE_CHUNK.CHUNK_INDEX.eq(chunkIndex)));
    }

    public KnowledgeChunkDO findLatestServingChunk(String docId, long parseVersion) {
        return dsl.selectFrom(T_KNOWLEDGE_CHUNK)
                .where(T_KNOWLEDGE_CHUNK.DOC_ID.eq(docId))
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .and(T_KNOWLEDGE_CHUNK.PUBLISHED.isTrue())
                .and(T_KNOWLEDGE_CHUNK.PARSE_VERSION.eq(parseVersion))
                .orderBy(T_KNOWLEDGE_CHUNK.CHUNK_INDEX.desc(), T_KNOWLEDGE_CHUNK.ID.desc())
                .limit(1)
                .fetchOne(this::toDO);
    }

    public boolean existsServingContentHash(String docId, long parseVersion, String contentHash, String excludingId) {
        Condition cond = T_KNOWLEDGE_CHUNK.DOC_ID.eq(docId)
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .and(T_KNOWLEDGE_CHUNK.PUBLISHED.isTrue())
                .and(T_KNOWLEDGE_CHUNK.PARSE_VERSION.eq(parseVersion))
                .and(T_KNOWLEDGE_CHUNK.CONTENT_HASH.eq(contentHash));
        if (excludingId != null) {
            cond = cond.and(T_KNOWLEDGE_CHUNK.ID.ne(excludingId));
        }
        return dsl.fetchExists(dsl.selectOne().from(T_KNOWLEDGE_CHUNK).where(cond));
    }

    public PageResult<KnowledgeChunkDO> findServingPage(
            String docId, long parseVersion, Integer enabled, long current, long size) {
        Condition cond = T_KNOWLEDGE_CHUNK.DOC_ID.eq(docId)
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .and(T_KNOWLEDGE_CHUNK.PUBLISHED.isTrue())
                .and(T_KNOWLEDGE_CHUNK.PARSE_VERSION.eq(parseVersion));
        if (enabled != null) {
            cond = cond.and(T_KNOWLEDGE_CHUNK.ENABLED.eq(enabled.shortValue()));
        }
        Long total = dsl.selectCount().from(T_KNOWLEDGE_CHUNK).where(cond).fetchOne(0, Long.class);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return PageResult.empty(current, size);
        }
        long offset = (current - 1L) * size;
        List<KnowledgeChunkDO> records = dsl.selectFrom(T_KNOWLEDGE_CHUNK)
                .where(cond)
                .orderBy(T_KNOWLEDGE_CHUNK.CHUNK_INDEX.asc(), T_KNOWLEDGE_CHUNK.ID.asc())
                .limit(size)
                .offset(offset)
                .fetch(this::toDO);
        return PageResult.of(records, totalCount, current, size);
    }

    public long countActivePublishedChunks(String docId, long parseVersion) {
        Long count = dsl.selectCount()
                .from(T_KNOWLEDGE_CHUNK)
                .where(T_KNOWLEDGE_CHUNK.DOC_ID.eq(docId))
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .and(T_KNOWLEDGE_CHUNK.PUBLISHED.isTrue())
                .and(T_KNOWLEDGE_CHUNK.PARSE_VERSION.eq(parseVersion))
                .fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    public long countActivePublishedNonParentChunks(String docId, long parseVersion) {
        Long count = dsl.selectCount()
                .from(T_KNOWLEDGE_CHUNK)
                .where(T_KNOWLEDGE_CHUNK.DOC_ID.eq(docId))
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .and(T_KNOWLEDGE_CHUNK.PUBLISHED.isTrue())
                .and(T_KNOWLEDGE_CHUNK.PARSE_VERSION.eq(parseVersion))
                .and(T_KNOWLEDGE_CHUNK.CHUNK_TYPE.ne("parent_text"))
                .fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    public List<KnowledgeChunkDO> listPublishedTextAndParentChunks(String docId, long parseVersion) {
        return dsl.selectFrom(T_KNOWLEDGE_CHUNK)
                .where(T_KNOWLEDGE_CHUNK.DOC_ID.eq(docId))
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .and(T_KNOWLEDGE_CHUNK.PUBLISHED.isTrue())
                .and(T_KNOWLEDGE_CHUNK.PARSE_VERSION.eq(parseVersion))
                .and(T_KNOWLEDGE_CHUNK.CHUNK_TYPE.in("text", "parent_text"))
                .orderBy(T_KNOWLEDGE_CHUNK.CHUNK_INDEX.asc(), T_KNOWLEDGE_CHUNK.ID.asc())
                .fetch(this::toDO);
    }

    public boolean existsServingChunks(String docId, long parseVersion) {
        return dsl.fetchExists(
                dsl.selectOne()
                        .from(T_KNOWLEDGE_CHUNK)
                        .where(T_KNOWLEDGE_CHUNK.DOC_ID.eq(docId))
                        .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                        .and(T_KNOWLEDGE_CHUNK.PUBLISHED.isTrue())
                        .and(T_KNOWLEDGE_CHUNK.PARSE_VERSION.eq(parseVersion))
                        .and(T_KNOWLEDGE_CHUNK.ENABLED.eq((short) 1))
                        .and(T_KNOWLEDGE_CHUNK.CHUNK_TYPE.ne("parent_text")));
    }

    public List<KnowledgeChunkDO> listByDocId(String docId) {
        return dsl.selectFrom(T_KNOWLEDGE_CHUNK)
                .where(T_KNOWLEDGE_CHUNK.DOC_ID.eq(docId))
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .fetch(this::toDO);
    }

    public List<KnowledgeChunkDO> listPublishedForPostprocess(
            String docId, String kbId, long parseVersion, List<String> ids) {
        if (ids != null && ids.isEmpty()) {
            return List.of();
        }
        Condition cond = T_KNOWLEDGE_CHUNK.DOC_ID.eq(docId)
                .and(T_KNOWLEDGE_CHUNK.KB_ID.eq(kbId))
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .and(T_KNOWLEDGE_CHUNK.ENABLED.eq((short) 1))
                .and(T_KNOWLEDGE_CHUNK.PUBLISHED.isTrue())
                .and(T_KNOWLEDGE_CHUNK.PARSE_VERSION.eq(parseVersion))
                .and(T_KNOWLEDGE_CHUNK.CHUNK_TYPE.in("text", "image_ocr", "image_caption"));
        if (ids != null) {
            cond = cond.and(T_KNOWLEDGE_CHUNK.ID.in(ids));
        }
        return dsl.selectFrom(T_KNOWLEDGE_CHUNK).where(cond).fetch(this::toDO);
    }

    public int insert(KnowledgeChunkDO c) {
        if (c.getId() == null) {
            c.setId(IdGenerator.nextIdStr());
        }
        LocalDateTime now = LocalDateTime.now();
        if (c.getCreateTime() == null) {
            c.setCreateTime(JooqPgSupport.toDate(now));
        }
        if (c.getUpdateTime() == null) {
            c.setUpdateTime(JooqPgSupport.toDate(now));
        }
        if (c.getDeleted() == null) {
            c.setDeleted(0);
        }
        return dsl.insertInto(T_KNOWLEDGE_CHUNK)
                .set(T_KNOWLEDGE_CHUNK.ID, c.getId())
                .set(T_KNOWLEDGE_CHUNK.GENERATION_TASK_ID, c.getGenerationTaskId())
                .set(T_KNOWLEDGE_CHUNK.KB_ID, c.getKbId())
                .set(T_KNOWLEDGE_CHUNK.DOC_ID, c.getDocId())
                .set(T_KNOWLEDGE_CHUNK.CHUNK_INDEX, c.getChunkIndex())
                .set(T_KNOWLEDGE_CHUNK.CONTENT, c.getContent())
                .set(T_KNOWLEDGE_CHUNK.START_OFFSET, c.getStartOffset())
                .set(T_KNOWLEDGE_CHUNK.END_OFFSET, c.getEndOffset())
                .set(T_KNOWLEDGE_CHUNK.PUBLISHED, c.getPublished() != null ? c.getPublished() : Boolean.FALSE)
                .set(T_KNOWLEDGE_CHUNK.CONTEXT_HEADER, c.getContextHeader() != null ? c.getContextHeader() : "")
                .set(T_KNOWLEDGE_CHUNK.CONTEXT_BODY, c.getContextBody() != null ? c.getContextBody() : "")
                .set(T_KNOWLEDGE_CHUNK.SOURCE_LOCATORS, JooqPgSupport.jsonb(c.getSourceLocators() != null ? c.getSourceLocators() : "[]"))
                .set(T_KNOWLEDGE_CHUNK.CHUNK_TYPE, c.getChunkType() != null ? c.getChunkType() : "text")
                .set(T_KNOWLEDGE_CHUNK.PARENT_CHUNK_ID, c.getParentChunkId())
                .set(T_KNOWLEDGE_CHUNK.IMAGE_REF, c.getImageRef())
                .set(T_KNOWLEDGE_CHUNK.PARSE_VERSION, c.getParseVersion())
                .set(T_KNOWLEDGE_CHUNK.PRE_CHUNK_ID, c.getPreChunkId())
                .set(T_KNOWLEDGE_CHUNK.NEXT_CHUNK_ID, c.getNextChunkId())
                .set(T_KNOWLEDGE_CHUNK.RELATION_CHUNKS, JooqPgSupport.jsonb(c.getRelationChunks() != null ? c.getRelationChunks() : "[]"))
                .set(T_KNOWLEDGE_CHUNK.EVIDENCE_CHUNK_IDS, JooqPgSupport.jsonb(c.getEvidenceChunkIds() != null ? c.getEvidenceChunkIds() : "[]"))
                .set(T_KNOWLEDGE_CHUNK.INDEX_CONTENT, c.getIndexContent() != null ? c.getIndexContent() : "")
                .set(T_KNOWLEDGE_CHUNK.CONTENT_HASH, c.getContentHash())
                .set(T_KNOWLEDGE_CHUNK.CHAR_COUNT, c.getCharCount())
                .set(T_KNOWLEDGE_CHUNK.TOKEN_COUNT, c.getTokenCount())
                .set(T_KNOWLEDGE_CHUNK.ENABLED, c.getEnabled() == null ? (short) 1 : c.getEnabled().shortValue())
                .set(T_KNOWLEDGE_CHUNK.CREATED_BY, c.getCreatedBy())
                .set(T_KNOWLEDGE_CHUNK.UPDATED_BY, c.getUpdatedBy())
                .set(T_KNOWLEDGE_CHUNK.CREATE_TIME, JooqPgSupport.toLocalDateTime(c.getCreateTime()))
                .set(T_KNOWLEDGE_CHUNK.UPDATE_TIME, JooqPgSupport.toLocalDateTime(c.getUpdateTime()))
                .set(T_KNOWLEDGE_CHUNK.DELETED, c.getDeleted().shortValue())
                .execute();
    }

    public int updateById(KnowledgeChunkDO c) {
        LocalDateTime updateTime = c.getUpdateTime() != null
                ? JooqPgSupport.toLocalDateTime(c.getUpdateTime())
                : LocalDateTime.now();
        return dsl.update(T_KNOWLEDGE_CHUNK)
                .set(T_KNOWLEDGE_CHUNK.CONTENT, c.getContent())
                .set(T_KNOWLEDGE_CHUNK.START_OFFSET, c.getStartOffset())
                .set(T_KNOWLEDGE_CHUNK.END_OFFSET, c.getEndOffset())
                .set(T_KNOWLEDGE_CHUNK.CONTEXT_HEADER, c.getContextHeader())
                .set(T_KNOWLEDGE_CHUNK.CONTEXT_BODY, c.getContextBody())
                .set(T_KNOWLEDGE_CHUNK.SOURCE_LOCATORS, JooqPgSupport.jsonb(c.getSourceLocators()))
                .set(T_KNOWLEDGE_CHUNK.INDEX_CONTENT, c.getIndexContent() != null ? c.getIndexContent() : "")
                .set(T_KNOWLEDGE_CHUNK.CONTENT_HASH, c.getContentHash())
                .set(T_KNOWLEDGE_CHUNK.CHAR_COUNT, c.getCharCount())
                .set(T_KNOWLEDGE_CHUNK.TOKEN_COUNT, c.getTokenCount())
                .set(T_KNOWLEDGE_CHUNK.ENABLED, c.getEnabled() == null ? null : c.getEnabled().shortValue())
                .set(T_KNOWLEDGE_CHUNK.UPDATED_BY, c.getUpdatedBy())
                .set(T_KNOWLEDGE_CHUNK.UPDATE_TIME, updateTime)
                .where(T_KNOWLEDGE_CHUNK.ID.eq(c.getId()))
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int deleteById(String id) {
        return dsl.update(T_KNOWLEDGE_CHUNK)
                .set(T_KNOWLEDGE_CHUNK.DELETED, DELETED)
                .set(T_KNOWLEDGE_CHUNK.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_CHUNK.ID.eq(id))
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int deleteByDocId(String docId) {
        return dsl.update(T_KNOWLEDGE_CHUNK)
                .set(T_KNOWLEDGE_CHUNK.DELETED, DELETED)
                .set(T_KNOWLEDGE_CHUNK.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_CHUNK.DOC_ID.eq(docId))
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int deleteByKbId(String kbId) {
        return dsl.update(T_KNOWLEDGE_CHUNK)
                .set(T_KNOWLEDGE_CHUNK.DELETED, DELETED)
                .set(T_KNOWLEDGE_CHUNK.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_CHUNK.KB_ID.eq(kbId))
                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED))
                .execute();
    }

    // -------------------------------------------------------------------------
    // Retrieval & Vector / BM25 / FTS Queries
    // -------------------------------------------------------------------------

    public List<VectorHit> searchVectors(String collectionName, String vector, int limit) {
        return searchVectors(collectionName, vector, limit, OffsetDateTime.now(ZoneOffset.UTC));
    }

    public List<VectorHit> searchVectors(String collectionName, String vector, int limit, OffsetDateTime asOf) {
        int candidateLimit = Math.min(1000, Math.max(limit * 4, 80));
        return dsl.resultQuery(
                        """
                        WITH ann AS (
                            SELECT v.id,v.collection_name,v.content,v.metadata,
                                   v.embedding <=> CAST(? AS vector) AS distance
                            FROM t_knowledge_vector v
                            WHERE v.collection_name=?
                              AND v.serving_eligible=TRUE
                              AND v.doc_effective_from_bound <= ?::timestamptz
                              AND v.doc_effective_to_bound > ?::timestamptz
                              AND v.embedding IS NOT NULL
                            ORDER BY v.embedding <=> CAST(? AS vector)
                            LIMIT ?
                        )
                        SELECT a.id,c.doc_id,c.kb_id,""" + DISPLAY_CONTENT + " AS content,"
                                + " d.doc_name,d.file_type,a.distance,c.source_locators::text AS source_locators, "
                                + GOVERNANCE_COLUMNS + "\n"
                                + SCOPE_JOIN + "\n"
                                + "JOIN ann a ON a.id=c.id AND a.collection_name=kb.collection_name\n"
                                + "WHERE " + ELIGIBLE_FILTER + "\n"
                                + """
                                  AND kb.vector_enabled=TRUE AND c.chunk_type<>'parent_text'
                                  AND a.metadata->>'doc_id'=d.id AND a.content=c.content
                                ORDER BY a.distance,a.id LIMIT ?
                                """,
                        vector, collectionName, JooqPgSupport.timestamptz(asOf), JooqPgSupport.timestamptz(asOf), vector, candidateLimit,
                        collectionName, JooqPgSupport.timestamptz(asOf), JooqPgSupport.timestamptz(asOf), limit)
                .fetch(this::toVectorHit);
    }

    public List<VectorHit> searchVectorsExactInWindow(
            String collectionName, String vector, int limit, OffsetDateTime asOf) {
        int candidateLimit = Math.min(1000, Math.max(limit * 4, 80));
        return dsl.resultQuery(
                        """
                        WITH window_vectors AS MATERIALIZED (
                            SELECT v.id,v.embedding <=> CAST(? AS vector) AS distance
                            FROM t_knowledge_vector v
                            WHERE v.collection_name=?
                              AND v.serving_eligible=TRUE
                              AND v.doc_effective_from_bound <= ?::timestamptz
                              AND v.doc_effective_to_bound > ?::timestamptz
                              AND v.embedding IS NOT NULL
                        ),
                        candidates AS (
                            SELECT id,distance FROM window_vectors
                            ORDER BY distance,id LIMIT ?
                        )
                        SELECT a.id,c.doc_id,c.kb_id,""" + DISPLAY_CONTENT + " AS content,"
                                + " d.doc_name,d.file_type,a.distance,c.source_locators::text AS source_locators, "
                                + GOVERNANCE_COLUMNS + "\n"
                                + SCOPE_JOIN + "\n"
                                + "JOIN candidates a ON a.id=c.id\n"
                                + "JOIN t_knowledge_vector v ON v.id=c.id AND v.collection_name=kb.collection_name\n"
                                + "WHERE " + ELIGIBLE_FILTER + "\n"
                                + """
                                  AND kb.vector_enabled=TRUE AND c.chunk_type<>'parent_text'
                                  AND v.metadata->>'doc_id'=d.id AND v.content=c.content
                                ORDER BY a.distance,a.id LIMIT ?
                                """,
                        vector, collectionName, JooqPgSupport.timestamptz(asOf), JooqPgSupport.timestamptz(asOf), candidateLimit,
                        collectionName, JooqPgSupport.timestamptz(asOf), JooqPgSupport.timestamptz(asOf), limit)
                .fetch(this::toVectorHit);
    }

    public record IndexedVectorHit(int queryIndex, VectorHit hit) { }

    /**
     * 单次 SQL 批量执行多个查询向量的 ANN 检索（使用 unnest + CROSS JOIN LATERAL），
     * 按 queryIndex（0-based）与距离顺序返回。
     */
    public List<IndexedVectorHit> searchVectorsBatch(
            String collectionName, List<String> vectors, int limit, OffsetDateTime asOf) {
        if (vectors == null || vectors.isEmpty()) {
            return List.of();
        }
        int candidateLimit = Math.min(1000, Math.max(limit * 4, 80));
        var ts = JooqPgSupport.timestamptz(asOf);
        return dsl.resultQuery(
                        """
                        SELECT q.ord - 1 AS query_idx, r.id, r.doc_id, r.kb_id, r.content, r.doc_name, r.file_type,
                               r.distance, r.source_locators, r.authority_tier, r.version_label,
                               r.effective_from, r.effective_to, r.published_parse_version
                        FROM unnest(?::text[]) WITH ORDINALITY AS q(vec_text, ord)
                        CROSS JOIN LATERAL (
                            WITH ann AS (
                                SELECT v.id, v.collection_name, v.content, v.metadata,
                                       v.embedding <=> CAST(q.vec_text AS vector) AS distance
                                FROM t_knowledge_vector v
                                WHERE v.collection_name=?
                                  AND v.serving_eligible=TRUE
                                  AND v.doc_effective_from_bound <= ?::timestamptz
                                  AND v.doc_effective_to_bound > ?::timestamptz
                                  AND v.embedding IS NOT NULL
                                ORDER BY v.embedding <=> CAST(q.vec_text AS vector)
                                LIMIT ?
                            )
                            SELECT a.id, c.doc_id, c.kb_id,""" + DISPLAY_CONTENT + " AS content,"
                                + " d.doc_name, d.file_type, a.distance, c.source_locators::text AS source_locators, "
                                + GOVERNANCE_COLUMNS + "\n"
                                + SCOPE_JOIN + "\n"
                                + "JOIN ann a ON a.id=c.id AND a.collection_name=kb.collection_name\n"
                                + "WHERE " + ELIGIBLE_FILTER + "\n"
                                + """
                                      AND kb.vector_enabled=TRUE AND c.chunk_type<>'parent_text'
                                      AND a.metadata->>'doc_id'=d.id AND a.content=c.content
                                    ORDER BY a.distance, a.id LIMIT ?
                        ) r
                        ORDER BY q.ord, r.distance, r.id
                        """,
                        vectors.toArray(String[]::new),
                        collectionName, ts, ts, candidateLimit,
                        collectionName, ts, ts, limit)
                .fetch(rec -> new IndexedVectorHit(
                        rec.get("query_idx", Integer.class),
                        toVectorHit(rec)));
    }

    /**
     * 单次 SQL 批量执行时间窗内多向量精确检索（小语料免全表扫描）。
     */
    public List<IndexedVectorHit> searchVectorsExactInWindowBatch(
            String collectionName, List<String> vectors, int limit, OffsetDateTime asOf) {
        if (vectors == null || vectors.isEmpty()) {
            return List.of();
        }
        int candidateLimit = Math.min(1000, Math.max(limit * 4, 80));
        var ts = JooqPgSupport.timestamptz(asOf);
        return dsl.resultQuery(
                        """
                        SELECT q.ord - 1 AS query_idx, r.id, r.doc_id, r.kb_id, r.content, r.doc_name, r.file_type,
                               r.distance, r.source_locators, r.authority_tier, r.version_label,
                               r.effective_from, r.effective_to, r.published_parse_version
                        FROM unnest(?::text[]) WITH ORDINALITY AS q(vec_text, ord)
                        CROSS JOIN LATERAL (
                            WITH window_vectors AS MATERIALIZED (
                                SELECT v.id, v.embedding <=> CAST(q.vec_text AS vector) AS distance
                                FROM t_knowledge_vector v
                                WHERE v.collection_name=?
                                  AND v.serving_eligible=TRUE
                                  AND v.doc_effective_from_bound <= ?::timestamptz
                                  AND v.doc_effective_to_bound > ?::timestamptz
                                  AND v.embedding IS NOT NULL
                            ),
                            candidates AS (
                                SELECT id, distance FROM window_vectors
                                ORDER BY distance, id LIMIT ?
                            )
                            SELECT a.id, c.doc_id, c.kb_id,""" + DISPLAY_CONTENT + " AS content,"
                                + " d.doc_name, d.file_type, a.distance, c.source_locators::text AS source_locators, "
                                + GOVERNANCE_COLUMNS + "\n"
                                + SCOPE_JOIN + "\n"
                                + "JOIN candidates a ON a.id=c.id\n"
                                + "JOIN t_knowledge_vector v ON v.id=c.id AND v.collection_name=kb.collection_name\n"
                                + "WHERE " + ELIGIBLE_FILTER + "\n"
                                + """
                                      AND kb.vector_enabled=TRUE AND c.chunk_type<>'parent_text'
                                      AND v.metadata->>'doc_id'=d.id AND v.content=c.content
                                    ORDER BY a.distance, a.id LIMIT ?
                        ) r
                        ORDER BY q.ord, r.distance, r.id
                        """,
                        vectors.toArray(String[]::new),
                        collectionName, ts, ts, candidateLimit,
                        collectionName, ts, ts, limit)
                .fetch(rec -> new IndexedVectorHit(
                        rec.get("query_idx", Integer.class),
                        toVectorHit(rec)));
    }

    public List<VectorHit> searchVectorsExact(String collectionName, String vector, int limit) {
        return searchVectorsExact(collectionName, vector, limit, OffsetDateTime.now(ZoneOffset.UTC));
    }

    public List<VectorHit> searchVectorsExact(String collectionName, String vector, int limit, OffsetDateTime asOf) {
        return dsl.resultQuery(
                        """
                        WITH eligible AS MATERIALIZED (
                            SELECT v.id,c.doc_id,c.kb_id,""" + DISPLAY_CONTENT + " AS content,"
                                + " c.source_locators::text AS source_locators,v.embedding,d.doc_name,d.file_type, "
                                + GOVERNANCE_COLUMNS + "\n"
                                + SCOPE_JOIN + "\n"
                                + "JOIN t_knowledge_vector v ON v.id=c.id AND v.collection_name=kb.collection_name\n"
                                + "WHERE " + ELIGIBLE_FILTER + "\n"
                                + """
                                  AND kb.vector_enabled=TRUE AND c.chunk_type<>'parent_text'
                                  AND v.metadata->>'doc_id'=d.id AND v.content=c.content AND v.embedding IS NOT NULL
                        )
                        SELECT id,doc_id,kb_id,content,doc_name,file_type,source_locators,
                               authority_tier,version_label,effective_from,effective_to,published_parse_version,
                               embedding <=> CAST(? AS vector) AS distance
                        FROM eligible ORDER BY distance,id LIMIT ?
                        """,
                        collectionName, JooqPgSupport.timestamptz(asOf), JooqPgSupport.timestamptz(asOf), vector, limit)
                .fetch(this::toVectorHit);
    }

    public boolean hasAtLeastCollectionVectors(String collectionName, int threshold) {
        return hasAtLeastCollectionVectors(collectionName, threshold, OffsetDateTime.now(ZoneOffset.UTC));
    }

    public boolean hasAtLeastCollectionVectors(String collectionName, int threshold, OffsetDateTime asOf) {
        Boolean res = dsl.resultQuery(
                        """
                        SELECT count(*) >= ? FROM (
                            SELECT 1 FROM t_knowledge_vector v
                            WHERE v.collection_name=?
                              AND v.serving_eligible=TRUE
                              AND v.doc_effective_from_bound <= ?::timestamptz
                              AND v.doc_effective_to_bound > ?::timestamptz
                              AND v.embedding IS NOT NULL
                            LIMIT ?
                        ) sampled
                        """,
                        threshold, collectionName, JooqPgSupport.timestamptz(asOf), JooqPgSupport.timestamptz(asOf), threshold)
                .fetchOne(0, Boolean.class);
        return Boolean.TRUE.equals(res);
    }

    public boolean hasStagedCollectionVectors(String collectionName) {
        Boolean res = dsl.resultQuery(
                        """
                        SELECT EXISTS(
                            SELECT 1 FROM t_knowledge_base kb
                            JOIN t_knowledge_document d ON d.kb_id=kb.id
                            JOIN t_knowledge_chunk c ON c.doc_id=d.id AND c.kb_id=kb.id
                            JOIN t_knowledge_vector v ON v.id=c.id AND v.collection_name=kb.collection_name
                            WHERE kb.collection_name=? AND c.deleted=0 AND NOT c.published
                        )
                        """,
                        collectionName)
                .fetchOne(0, Boolean.class);
        return Boolean.TRUE.equals(res);
    }

    public boolean supportsHnswIterativeScan() {
        Boolean res = dsl.resultQuery(
                        """
                        SELECT CAST('[0]' AS vector) IS NOT NULL
                           AND EXISTS (SELECT 1 FROM pg_settings WHERE name='hnsw.iterative_scan')
                        """)
                .fetchOne(0, Boolean.class);
        return Boolean.TRUE.equals(res);
    }

    public Integer hnswSearchBudget() {
        return dsl.resultQuery("SELECT COALESCE(current_setting('hnsw.ef_search', true)::int, 40)")
                .fetchOne(0, Integer.class);
    }

    public String enableHnswIterativeScan() {
        return dsl.resultQuery("SELECT set_config('hnsw.iterative_scan','relaxed_order',true)")
                .fetchOne(0, String.class);
    }

    public boolean hasBm25Index() {
        Boolean res = dsl.resultQuery("SELECT to_regclass('public.idx_chunk_bm25') IS NOT NULL")
                .fetchOne(0, Boolean.class);
        return Boolean.TRUE.equals(res);
    }

    public String findKeywordEnabledKbId(String collectionName) {
        return dsl.resultQuery(
                        """
                        SELECT id
                        FROM t_knowledge_base
                        WHERE collection_name = ?
                          AND deleted = 0
                          AND keyword_enabled = TRUE
                        LIMIT 1
                        """,
                        collectionName)
                .fetchOne(0, String.class);
    }

    public List<VectorHit> searchKeywordsBm25(String kbId, String collectionName, String question, int limit) {
        return searchKeywordsBm25(kbId, collectionName, question, limit, Math.min(1000, Math.max(limit * 2, 60)),
                        OffsetDateTime.now(ZoneOffset.UTC))
                .stream()
                .filter(row -> row.getHit() != null)
                .map(Bm25Row::getHit)
                .toList();
    }

    public List<Bm25Row> searchKeywordsBm25(
            String kbId, String collectionName, String question, int limit, int candidateLimit, OffsetDateTime asOf) {
        return dsl.resultQuery(
                        """
                        WITH bm25_hits AS MATERIALIZED (
                            SELECT c.id, c.doc_id, c.kb_id, pdb.score(c.id) AS distance
                            FROM t_knowledge_chunk c
                            WHERE c.kb_id = ?
                              AND c.serving_eligible = TRUE
                              AND c.doc_effective_from_bound <= ?::timestamptz
                              AND c.doc_effective_to_bound > ?::timestamptz
                              AND c.index_content ||| ?
                            ORDER BY distance DESC
                            LIMIT ?
                        ), qualified AS (
                        SELECT c.id, c.doc_id, c.kb_id, """ + DISPLAY_CONTENT + " AS content,"
                                + " c.source_locators::text AS source_locators, d.doc_name, d.file_type, s.distance, "
                                + GOVERNANCE_COLUMNS + "\n"
                                + """
                        FROM bm25_hits s
                        JOIN t_knowledge_chunk c ON c.id = s.id AND c.doc_id = s.doc_id AND c.kb_id = s.kb_id
                        JOIN t_knowledge_document d ON d.id = s.doc_id AND d.kb_id = s.kb_id
                        JOIN t_knowledge_base kb ON kb.id = s.kb_id
                        WHERE """ + ELIGIBLE_FILTER + """
                          AND kb.keyword_enabled = TRUE AND c.chunk_type <> 'parent_text'
                        ORDER BY s.distance DESC, c.id
                        LIMIT ?
                        )
                        SELECT q.id, q.doc_id, q.kb_id, q.content, q.doc_name, q.file_type, q.distance,
                               q.source_locators, q.authority_tier, q.version_label, q.effective_from,
                               q.effective_to, q.published_parse_version, w.window_full
                        FROM (SELECT count(*) = ? AS window_full FROM bm25_hits) w
                        LEFT JOIN qualified q ON TRUE
                        ORDER BY q.distance DESC, q.id
                        """,
                        kbId, JooqPgSupport.timestamptz(asOf), JooqPgSupport.timestamptz(asOf), question, candidateLimit,
                        collectionName, JooqPgSupport.timestamptz(asOf), JooqPgSupport.timestamptz(asOf), limit, candidateLimit)
                .fetch(this::toBm25Row);
    }

    public List<VectorHit> searchKeywordByTermBm25(
            String kbId, String collectionName, String term, List<String> excludedIds, int limit) {
        return searchKeywordByTermBm25(kbId, collectionName, term, excludedIds, limit,
                        Math.min(400, Math.max(limit * 4, 40)), OffsetDateTime.now(ZoneOffset.UTC))
                .stream()
                .filter(row -> row.getHit() != null)
                .map(Bm25Row::getHit)
                .toList();
    }

    public List<Bm25Row> searchKeywordByTermBm25(
            String kbId, String collectionName, String term, List<String> excludedIds,
            int limit, int candidateLimit, OffsetDateTime asOf) {
        List<Object> args = new ArrayList<>();
        args.add(kbId);
        args.add(JooqPgSupport.timestamptz(asOf));
        args.add(JooqPgSupport.timestamptz(asOf));
        args.add(term);
        args.add(candidateLimit);
        args.add(collectionName);
        args.add(JooqPgSupport.timestamptz(asOf));
        args.add(JooqPgSupport.timestamptz(asOf));
        String excludedClause = "";
        if (excludedIds != null && !excludedIds.isEmpty()) {
            excludedClause = " AND c.id NOT IN ("
                    + excludedIds.stream().map(id -> "?").collect(Collectors.joining(","))
                    + ") ";
            args.addAll(excludedIds);
        }
        args.add(limit);
        args.add(candidateLimit);

        return dsl.resultQuery(
                        """
                        WITH bm25_hits AS MATERIALIZED (
                            SELECT c.id, c.doc_id, c.kb_id, pdb.score(c.id) AS distance
                            FROM t_knowledge_chunk c
                            WHERE c.kb_id = ?
                              AND c.serving_eligible = TRUE
                              AND c.doc_effective_from_bound <= ?::timestamptz
                              AND c.doc_effective_to_bound > ?::timestamptz
                              AND c.index_content &&& ?
                            ORDER BY distance DESC
                            LIMIT ?
                        ), qualified AS (
                        SELECT c.id, c.doc_id, c.kb_id, """ + DISPLAY_CONTENT + " AS content,"
                                + " c.source_locators::text AS source_locators, d.doc_name, d.file_type, s.distance, "
                                + GOVERNANCE_COLUMNS + "\n"
                                + """
                        FROM bm25_hits s
                        JOIN t_knowledge_chunk c ON c.id = s.id AND c.doc_id = s.doc_id AND c.kb_id = s.kb_id
                        JOIN t_knowledge_document d ON d.id = s.doc_id AND d.kb_id = s.kb_id
                        JOIN t_knowledge_base kb ON kb.id = s.kb_id
                        WHERE """ + ELIGIBLE_FILTER + """
                          AND kb.keyword_enabled = TRUE AND c.chunk_type <> 'parent_text'
                        """ + excludedClause + """
                        ORDER BY s.distance DESC, c.id
                        LIMIT ?
                        )
                        SELECT q.id, q.doc_id, q.kb_id, q.content, q.doc_name, q.file_type, q.distance,
                               q.source_locators, q.authority_tier, q.version_label, q.effective_from,
                               q.effective_to, q.published_parse_version, w.window_full
                        FROM (SELECT count(*) = ? AS window_full FROM bm25_hits) w
                        LEFT JOIN qualified q ON TRUE
                        ORDER BY q.distance DESC, q.id
                        """,
                        args.toArray())
                .fetch(this::toBm25Row);
    }

    public List<VectorHit> searchKeywords(String collectionName, String question, int limit) {
        return searchKeywords(collectionName, question, limit, OffsetDateTime.now(ZoneOffset.UTC));
    }

    public List<VectorHit> searchKeywords(String collectionName, String question, int limit, OffsetDateTime asOf) {
        return dsl.resultQuery(
                        """
                        WITH q AS (
                            SELECT documind_keyword_query(?) AS query
                        ),
                        scored AS (
                            SELECT c.id, c.doc_id, c.kb_id,
                                   ts_rank_cd('{0.1, 0.2, 0.4, 1.0}', c.search_vector, q.query) AS distance
                            FROM t_knowledge_chunk c
                            JOIN t_knowledge_document d ON d.id=c.doc_id AND d.kb_id=c.kb_id
                            JOIN t_knowledge_base kb ON kb.id=d.kb_id
                            CROSS JOIN q
                            WHERE """ + ELIGIBLE_FILTER + """
                              AND kb.keyword_enabled=TRUE AND c.chunk_type<>'parent_text'
                              AND c.search_vector @@ q.query
                            ORDER BY distance DESC, c.id
                            LIMIT ?
                        )
                        SELECT c.id, c.doc_id, c.kb_id, """ + DISPLAY_CONTENT + " AS content,"
                                + " c.source_locators::text AS source_locators, d.doc_name, d.file_type, s.distance, "
                                + GOVERNANCE_COLUMNS + "\n"
                                + """
                        FROM scored s
                        JOIN t_knowledge_chunk c ON c.id=s.id AND c.doc_id=s.doc_id AND c.kb_id=s.kb_id
                        JOIN t_knowledge_document d ON d.id=s.doc_id AND d.kb_id=s.kb_id
                        ORDER BY s.distance DESC, c.id
                        """,
                        question, collectionName, JooqPgSupport.timestamptz(asOf), JooqPgSupport.timestamptz(asOf), limit)
                .fetch(this::toVectorHit);
    }

    public List<VectorHit> searchKeywordByTerm(
            String collectionName, String question, String term, List<String> excludedIds, int limit) {
        return searchKeywordByTerm(collectionName, question, term, excludedIds, limit, OffsetDateTime.now(ZoneOffset.UTC));
    }

    public List<VectorHit> searchKeywordByTerm(
            String collectionName, String question, String term, List<String> excludedIds,
            int limit, OffsetDateTime asOf) {
        List<Object> args = new ArrayList<>();
        args.add(term);
        args.add(question);
        args.add(term);
        args.add(collectionName);
        args.add(JooqPgSupport.timestamptz(asOf));
        args.add(JooqPgSupport.timestamptz(asOf));
        String excludedClause = "";
        if (excludedIds != null && !excludedIds.isEmpty()) {
            excludedClause = " AND c.id NOT IN ("
                    + excludedIds.stream().map(id -> "?").collect(Collectors.joining(","))
                    + ") ";
            args.addAll(excludedIds);
        }
        args.add(limit);

        return dsl.resultQuery(
                        """
                        WITH q AS (
                            SELECT plainto_tsquery('simple', documind_lexical_text(?)) AS term_q,
                                   documind_keyword_query(?) || plainto_tsquery('simple', documind_lexical_text(?)) AS rank_q
                        ),
                        scored AS (
                            SELECT c.id, c.doc_id, c.kb_id,
                                   ts_rank_cd('{0.1, 0.2, 0.4, 1.0}', c.search_vector, q.rank_q) AS distance
                            FROM t_knowledge_chunk c
                            JOIN t_knowledge_document d ON d.id=c.doc_id AND d.kb_id=c.kb_id
                            JOIN t_knowledge_base kb ON kb.id=d.kb_id
                            CROSS JOIN q
                            WHERE """ + ELIGIBLE_FILTER + """
                              AND kb.keyword_enabled=TRUE AND c.chunk_type<>'parent_text'
                              AND c.search_vector @@ q.term_q
                            """ + excludedClause + """
                            ORDER BY distance DESC, c.id
                            LIMIT ?
                        )
                        SELECT c.id, c.doc_id, c.kb_id, """ + DISPLAY_CONTENT + " AS content,"
                                + " c.source_locators::text AS source_locators, d.doc_name, d.file_type, s.distance, "
                                + GOVERNANCE_COLUMNS + "\n"
                                + """
                        FROM scored s
                        JOIN t_knowledge_chunk c ON c.id=s.id AND c.doc_id=s.doc_id AND c.kb_id=s.kb_id
                        JOIN t_knowledge_document d ON d.id=s.doc_id AND d.kb_id=s.kb_id
                        ORDER BY s.distance DESC, c.id
                        """,
                        args.toArray())
                .fetch(this::toVectorHit);
    }

    public long countEligibleKeywordChunks(String collectionName) {
        Long count = dsl.resultQuery(
                        """
                        SELECT count(*)
                        FROM t_knowledge_chunk c
                        JOIN t_knowledge_base kb ON kb.id=c.kb_id
                        WHERE kb.collection_name=? AND kb.deleted=0 AND kb.keyword_enabled=TRUE
                          AND c.serving_eligible=TRUE
                        """,
                        collectionName)
                .fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    public List<TermDocFreq> countKeywordTermDocs(String collectionName, List<String> terms) {
        if (terms == null || terms.isEmpty()) {
            return List.of();
        }
        String valuesClause = terms.stream().map(t -> "(?)").collect(Collectors.joining(","));
        List<Object> args = new ArrayList<>();
        args.add(collectionName);
        args.addAll(terms);
        return dsl.resultQuery(
                        """
                        WITH target_kb AS MATERIALIZED (
                            SELECT id FROM t_knowledge_base
                            WHERE collection_name=? AND deleted=0 AND keyword_enabled=TRUE
                            LIMIT 1
                        ),
                        query_terms(term) AS (
                            VALUES %s
                        )
                        SELECT q.term,
                               COALESCE((SELECT count(*) FROM (
                                             SELECT 1
                                             FROM t_knowledge_chunk c
                                             WHERE c.kb_id = (SELECT id FROM target_kb)
                                               AND c.serving_eligible = TRUE
                                               AND c.deleted = 0 AND c.enabled = 1 AND c.chunk_type <> 'parent_text'
                                               AND c.search_vector @@ to_tsquery('simple', quote_literal(q.term))
                                             LIMIT 500
                                         ) capped), 0) AS doc_count
                        FROM query_terms q
                        """.formatted(valuesClause),
                        args.toArray())
                .fetch(r -> new TermDocFreq(
                        r.get("term", String.class),
                        r.get("doc_count", Long.class)));
    }

    public List<VectorHit> searchEntities(String collectionName, List<String> names, int limit) {
        return searchEntities(collectionName, names, limit, OffsetDateTime.now(ZoneOffset.UTC));
    }

    public List<VectorHit> searchEntities(
            String collectionName, List<String> names, int limit, OffsetDateTime asOf) {
        if (names == null || names.isEmpty()) {
            return List.of();
        }
        String placeholders = names.stream().map(n -> "?").collect(Collectors.joining(","));
        List<Object> args = new ArrayList<>();
        args.add(collectionName);
        args.addAll(names);
        args.add(collectionName);
        args.add(JooqPgSupport.timestamptz(asOf));
        args.add(JooqPgSupport.timestamptz(asOf));
        args.add(limit);

        return dsl.resultQuery(
                        """
                        WITH matches AS (
                            SELECT e.chunk_id,e.doc_id,e.kb_id, count(*)::double precision AS score,
                                   max(char_length(e.entity_key)) AS longest
                            FROM t_knowledge_base kb
                            JOIN t_chunk_entity e ON e.kb_id=kb.id
                            JOIN t_knowledge_chunk c ON c.id=e.chunk_id AND c.doc_id=e.doc_id AND c.kb_id=e.kb_id
                            WHERE kb.collection_name=? AND kb.deleted=0 AND e.entity_key IN (%s)
                              AND strpos(lower(normalize(c.content,NFKC)), e.entity_key) > 0
                            GROUP BY e.chunk_id,e.doc_id,e.kb_id
                        )
                        SELECT c.id,c.doc_id,c.kb_id,""" .formatted(placeholders) + DISPLAY_CONTENT + " AS content,"
                                + " c.source_locators::text AS source_locators,d.doc_name,d.file_type,m.score AS distance, "
                                + GOVERNANCE_COLUMNS + "\n"
                                + SCOPE_JOIN + "\n"
                                + "JOIN matches m ON m.chunk_id=c.id AND m.doc_id=c.doc_id AND m.kb_id=c.kb_id\n"
                                + "WHERE " + ELIGIBLE_FILTER + "\n"
                                + "AND c.chunk_type<>'parent_text'\n"
                                + "ORDER BY m.score DESC,m.longest DESC,c.id LIMIT ?",
                        args.toArray())
                .fetch(this::toVectorHit);
    }

    public List<VectorHit> readDocument(String collection, String docId, String chunkId, long version,
                                         String phrase, int radius, OffsetDateTime asOf) {
        return dsl.resultQuery("SELECT c.id, c.doc_id, c.kb_id, " + DISPLAY_CONTENT + " AS content,"
                        + " c.source_locators::text AS source_locators, d.doc_name, d.file_type, 0.0 AS distance, "
                        + GOVERNANCE_COLUMNS + "\n" + SCOPE_JOIN + """
                        JOIN t_knowledge_chunk a ON a.id=? AND a.doc_id=c.doc_id AND a.kb_id=c.kb_id
                          AND a.parse_version=c.parse_version AND a.enabled=1 AND a.deleted=0 AND a.published
                        WHERE """ + ELIGIBLE_FILTER + """
                          AND c.doc_id=? AND c.parse_version=? AND c.id<>a.id AND c.chunk_type='text'
                          AND CASE WHEN ?='' THEN abs(c.chunk_index-a.chunk_index)<=?
                                   ELSE strpos(lower(""" + DISPLAY_CONTENT + """
                                   ), lower(?))>0 END
                        ORDER BY abs(c.chunk_index-a.chunk_index), c.chunk_index, c.id
                        LIMIT 8
                        """, chunkId, collection, JooqPgSupport.timestamptz(asOf), JooqPgSupport.timestamptz(asOf),
                        docId, version, phrase, radius, phrase).fetch(this::toVectorHit);
    }

    public VectorHit firstServingChunk(String collection, String docId, OffsetDateTime asOf) {
        return dsl.resultQuery("SELECT c.id, c.doc_id, c.kb_id, " + DISPLAY_CONTENT + " AS content,"
                        + " c.source_locators::text AS source_locators, d.doc_name, d.file_type, 0.0 AS distance, "
                        + GOVERNANCE_COLUMNS + "\n" + SCOPE_JOIN + "WHERE " + ELIGIBLE_FILTER + "\n"
                        + "AND c.doc_id=? AND c.chunk_type='text' ORDER BY c.chunk_index,c.id LIMIT 1",
                collection, JooqPgSupport.timestamptz(asOf), JooqPgSupport.timestamptz(asOf), docId)
                .fetchOne(this::toVectorHit);
    }

    public List<KnowledgeChunkDO> eligibleChunks(String collectionName, List<String> ids) {
        return eligibleChunks(collectionName, ids, OffsetDateTime.now(ZoneOffset.UTC));
    }

    public List<KnowledgeChunkDO> eligibleChunks(String collectionName, List<String> ids, OffsetDateTime asOf) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(","));
        List<Object> args = new ArrayList<>();
        args.add(collectionName);
        args.add(JooqPgSupport.timestamptz(asOf));
        args.add(JooqPgSupport.timestamptz(asOf));
        args.addAll(ids);

        return dsl.resultQuery(
                        """
                        SELECT c.id, c.generation_task_id, c.kb_id, c.doc_id, c.chunk_index, c.content,
                               c.start_offset, c.end_offset, c.published, c.context_header, c.context_body,
                               c.source_locators::text AS source_locators, c.chunk_type, c.parent_chunk_id,
                               c.image_ref, c.parse_version, c.pre_chunk_id, c.next_chunk_id,
                               c.relation_chunks::text AS relation_chunks,
                               c.evidence_chunk_ids::text AS evidence_chunk_ids,
                               c.index_content, c.content_hash, c.char_count, c.token_count,
                               c.enabled, c.created_by, c.updated_by, c.create_time, c.update_time, c.deleted
                        """ + SCOPE_JOIN + "\n"
                                + "WHERE " + ELIGIBLE_FILTER + "\n"
                                + "AND c.id IN (" + placeholders + ")",
                        args.toArray())
                .fetch(r -> KnowledgeChunkDO.builder()
                        .id(r.get("id", String.class))
                        .generationTaskId(r.get("generation_task_id", String.class))
                        .kbId(r.get("kb_id", String.class))
                        .docId(r.get("doc_id", String.class))
                        .chunkIndex(r.get("chunk_index", Integer.class))
                        .content(r.get("content", String.class))
                        .startOffset(r.get("start_offset", Integer.class))
                        .endOffset(r.get("end_offset", Integer.class))
                        .published(r.get("published", Boolean.class))
                        .contextHeader(r.get("context_header", String.class))
                        .contextBody(r.get("context_body", String.class))
                        .sourceLocators(r.get("source_locators", String.class))
                        .chunkType(r.get("chunk_type", String.class))
                        .parentChunkId(r.get("parent_chunk_id", String.class))
                        .imageRef(r.get("image_ref", String.class))
                        .parseVersion(r.get("parse_version", Long.class))
                        .preChunkId(r.get("pre_chunk_id", String.class))
                        .nextChunkId(r.get("next_chunk_id", String.class))
                        .relationChunks(r.get("relation_chunks", String.class))
                        .evidenceChunkIds(r.get("evidence_chunk_ids", String.class))
                        .indexContent(r.get("index_content", String.class))
                        .contentHash(r.get("content_hash", String.class))
                        .charCount(r.get("char_count", Integer.class))
                        .tokenCount(r.get("token_count", Integer.class))
                        .enabled(r.get("enabled", Short.class) == null ? null : r.get("enabled", Short.class).intValue())
                        .createdBy(r.get("created_by", String.class))
                        .updatedBy(r.get("updated_by", String.class))
                        .createTime(JooqPgSupport.toDate(r.get("create_time", LocalDateTime.class)))
                        .updateTime(JooqPgSupport.toDate(r.get("update_time", LocalDateTime.class)))
                        .deleted(r.get("deleted", Short.class) == null ? null : r.get("deleted", Short.class).intValue())
                        .build());
    }

    public List<PublishedVersion> publishedVersions(String collectionName, List<String> ids, OffsetDateTime asOf) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(","));
        List<Object> args = new ArrayList<>();
        args.add(collectionName);
        args.add(JooqPgSupport.timestamptz(asOf));
        args.add(JooqPgSupport.timestamptz(asOf));
        args.addAll(ids);

        return dsl.resultQuery(
                        """
                        SELECT d.id, d.published_parse_version
                        FROM t_knowledge_document d JOIN t_knowledge_base kb ON kb.id=d.kb_id
                        WHERE kb.collection_name=? AND kb.deleted=0 AND d.deleted=0 AND d.enabled=1
                          AND d.published_parse_version > 0 AND """ + GOVERNANCE_FILTER + "\n"
                                + "AND d.id IN (" + placeholders + ")",
                        args.toArray())
                .fetch(r -> new PublishedVersion(
                        r.get("id", String.class),
                        r.get("published_parse_version", Long.class)));
    }

    private VectorHit toVectorHit(Record r) {
        if (r.get("id", String.class) == null) {
            return null;
        }
        return new VectorHit(
                r.get("id", String.class),
                r.get("doc_id", String.class),
                r.get("kb_id", String.class),
                r.get("content", String.class),
                r.get("doc_name", String.class),
                r.get("file_type", String.class),
                r.get("distance", Double.class),
                r.get("source_locators", String.class),
                r.get("authority_tier", Integer.class),
                r.get("version_label", String.class),
                r.get("effective_from", OffsetDateTime.class),
                r.get("effective_to", OffsetDateTime.class),
                r.get("published_parse_version", Long.class));
    }

    private Bm25Row toBm25Row(Record r) {
        Bm25Row row = new Bm25Row();
        row.setId(r.get("id", String.class));
        row.setWindowFull(Boolean.TRUE.equals(r.get("window_full", Boolean.class)));
        row.setHit(toVectorHit(r));
        return row;
    }

    private KnowledgeChunkDO toDO(TKnowledgeChunkRecord r) {
        return KnowledgeChunkDO.builder()
                .id(r.getId())
                .generationTaskId(r.getGenerationTaskId())
                .kbId(r.getKbId())
                .docId(r.getDocId())
                .chunkIndex(r.getChunkIndex())
                .content(r.getContent())
                .startOffset(r.getStartOffset())
                .endOffset(r.getEndOffset())
                .published(r.getPublished())
                .contextHeader(r.getContextHeader())
                .contextBody(r.getContextBody())
                .sourceLocators(JooqPgSupport.jsonbString(r.getSourceLocators()))
                .chunkType(r.getChunkType())
                .parentChunkId(r.getParentChunkId())
                .imageRef(r.getImageRef())
                .parseVersion(r.getParseVersion())
                .preChunkId(r.getPreChunkId())
                .nextChunkId(r.getNextChunkId())
                .relationChunks(JooqPgSupport.jsonbString(r.getRelationChunks()))
                .evidenceChunkIds(JooqPgSupport.jsonbString(r.getEvidenceChunkIds()))
                .indexContent(r.getIndexContent())
                .contentHash(r.getContentHash())
                .charCount(r.getCharCount())
                .tokenCount(r.getTokenCount())
                .enabled(r.getEnabled() == null ? null : r.getEnabled().intValue())
                .createdBy(r.getCreatedBy())
                .updatedBy(r.getUpdatedBy())
                .createTime(JooqPgSupport.toDate(r.getCreateTime()))
                .updateTime(JooqPgSupport.toDate(r.getUpdateTime()))
                .deleted(r.getDeleted() == null ? null : r.getDeleted().intValue())
                .build();
    }

    public record PublishedVersion(String docId, Long version) {}

    public record TermDocFreq(String term, long docCount) {}

    @Getter
    @Setter
    public static class Bm25Row {
        private String id;
        private VectorHit hit;
        private boolean windowFull;
    }

    public record VectorHit(String id, String docId, String kbId, String content, String docName,
                            String fileType, double distance, String sourceLocators,
                            Integer authorityTier, String versionLabel, OffsetDateTime effectiveFrom,
                            OffsetDateTime effectiveTo, Long publishedParseVersion) {
        public VectorHit(String id, String docId, String kbId, String content, String docName,
                         String fileType, double distance, String sourceLocators) {
            this(id, docId, kbId, content, docName, fileType, distance, sourceLocators,
                    null, null, null, null, null);
        }

        public VectorHit(String id, String docId, String kbId, String content, String docName,
                         String fileType, double distance) {
            this(id, docId, kbId, content, docName, fileType, distance, "[]");
        }
    }
}
