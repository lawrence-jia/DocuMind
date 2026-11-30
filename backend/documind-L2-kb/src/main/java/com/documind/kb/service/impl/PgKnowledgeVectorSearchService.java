package com.documind.kb.service.impl;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.repository.vector.config.RagVectorProperties;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.StringJoiner;

/**
 * pgvector 检索的业务过滤：向量保留不等于允许返回，业务表是启停状态的唯一来源。
 *
 * <p>检索采用两阶段路径以兼顾 HNSW 索引性能与业务过滤正确性：先在内层单表 {@code ann} CTE 按 {@code collection_name}
 * 获取有序 ANN 候选（在 pgvector 0.8+ 只读事务中开启 {@code hnsw.iterative_scan=relaxed_order} 避免 {@code ef_search}
 * 提前截断），再在外层关联文档/分块/知识库业务表完成启停状态过滤；当集合向量达到候选上限且后过滤导致不足 {@code topK} 时，
 * 自动回退至 {@code MATERIALIZED} 精确路径兜底，避免召回坍塌。 查询遵循 PostgreSQL 语句快照；禁用提交后的新查询会过滤，已开始的查询不被追溯取消。
 */
@Service
@ConditionalOnProperty(name = "rag.vector.type", havingValue = "pg", matchIfMissing = true)
public class PgKnowledgeVectorSearchService implements KnowledgeVectorSearchService {
    private static final int ANN_MIN_CANDIDATES = 80;
    private static final int ANN_CANDIDATE_MULTIPLIER = 4;
    private static final int ANN_MAX_CANDIDATES = 1000;

    private static final String ANN_SEARCH_SQL = """
            WITH ann AS (
                SELECT v.id, v.collection_name, v.content, v.metadata,
                       v.embedding <=> CAST(? AS vector) AS distance
                FROM t_knowledge_vector v
                WHERE v.collection_name = ? AND v.embedding IS NOT NULL
                ORDER BY v.embedding <=> CAST(? AS vector)
                LIMIT LEAST(1000, GREATEST(? * 4, 80))
            )
            SELECT a.id, c.doc_id, c.kb_id, c.content, d.doc_name, d.file_type, a.distance
            FROM ann a
            JOIN t_knowledge_chunk c ON c.id = a.id
            JOIN t_knowledge_document d ON d.id = c.doc_id AND d.kb_id = c.kb_id
            JOIN t_knowledge_base kb ON kb.id = d.kb_id AND kb.collection_name = a.collection_name
            WHERE kb.deleted = 0
              AND c.enabled = 1 AND c.deleted = 0
              AND d.enabled = 1 AND d.deleted = 0
              AND a.metadata->>'doc_id' = d.id
              AND a.content = c.content
            ORDER BY a.distance, a.id
            LIMIT ?
            """;

    private static final String EXACT_SEARCH_SQL = """
            WITH eligible AS MATERIALIZED (
                SELECT v.id, c.doc_id, c.kb_id, c.content, v.embedding, d.doc_name, d.file_type
                FROM t_knowledge_vector v
                JOIN t_knowledge_chunk c ON c.id = v.id
                JOIN t_knowledge_document d ON d.id = c.doc_id AND d.kb_id = c.kb_id
                JOIN t_knowledge_base kb ON kb.id = d.kb_id AND kb.collection_name = v.collection_name
                WHERE v.collection_name = ?
                  AND kb.deleted = 0
                  AND c.enabled = 1 AND c.deleted = 0
                  AND d.enabled = 1 AND d.deleted = 0
                  AND v.metadata->>'doc_id' = d.id
                  AND v.content = c.content
                  AND v.embedding IS NOT NULL
            )
            SELECT id, doc_id, kb_id, content, doc_name, file_type, embedding <=> ?::vector AS distance
            FROM eligible
            ORDER BY distance, id
            LIMIT ?
            """;

    private static final String HAS_AT_LEAST_COLLECTION_VECTORS_SQL = """
            SELECT count(*) >= ? FROM (
                SELECT 1 FROM t_knowledge_vector
                WHERE collection_name = ? AND embedding IS NOT NULL
                LIMIT ?
            ) sampled
            """;

    private static final String SUPPORTS_ITERATIVE_SCAN_SQL = """
            SELECT CAST('[0]' AS vector) IS NOT NULL
               AND EXISTS (SELECT 1 FROM pg_settings WHERE name = 'hnsw.iterative_scan')
            """;

    private static final String ENABLE_ITERATIVE_SCAN_SQL =
            "SELECT set_config('hnsw.iterative_scan', 'relaxed_order', true)";

    private static final RowMapper<Hit> HIT_ROW_MAPPER =
            (rs, rowNum) ->
                    new Hit(
                            rs.getString("id"),
                            rs.getString("doc_id"),
                            rs.getString("kb_id"),
                            rs.getString("content"),
                            rs.getDouble("distance"),
                            rs.getString("doc_name"),
                            rs.getString("file_type"));

    private final JdbcTemplate jdbcTemplate;
    private final RagVectorProperties vectorProperties;
    private final TransactionTemplate readTransaction;
    private volatile Boolean iterativeScanSupported;

    @Autowired
    public PgKnowledgeVectorSearchService(
            JdbcTemplate jdbcTemplate,
            RagVectorProperties vectorProperties,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider) {
        this(
                jdbcTemplate,
                vectorProperties,
                readOnlyTemplate(
                        transactionManagerProvider == null
                                ? null
                                : transactionManagerProvider.getIfAvailable()));
    }

    public PgKnowledgeVectorSearchService(
            JdbcTemplate jdbcTemplate, RagVectorProperties vectorProperties) {
        this(jdbcTemplate, vectorProperties, (TransactionTemplate) null);
    }

    public PgKnowledgeVectorSearchService(
            JdbcTemplate jdbcTemplate,
            RagVectorProperties vectorProperties,
            PlatformTransactionManager transactionManager) {
        this(jdbcTemplate, vectorProperties, readOnlyTemplate(transactionManager));
    }

    private PgKnowledgeVectorSearchService(
            JdbcTemplate jdbcTemplate,
            RagVectorProperties vectorProperties,
            TransactionTemplate readTransaction) {
        this.jdbcTemplate = jdbcTemplate;
        this.vectorProperties = vectorProperties;
        this.readTransaction = readTransaction;
    }

    private static TransactionTemplate readOnlyTemplate(
            PlatformTransactionManager transactionManager) {
        if (transactionManager == null) {
            return null;
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(true);
        return template;
    }

    @Override
    public List<Hit> search(String collectionName, float[] queryVector, int topK) {
        if (collectionName == null || collectionName.isBlank()) throw new ClientException("向量空间不能为空");
        if (topK < 1 || topK > 200) throw new ClientException("topK 必须在 1 到 200 之间");
        if (queryVector == null || queryVector.length != vectorProperties.getDimension()) {
            throw new ClientException("查询向量维度不匹配");
        }
        StringJoiner literal = new StringJoiner(",", "[", "]");
        boolean nonzero = false;
        for (float value : queryVector) {
            if (!Float.isFinite(value)) throw new ClientException("查询向量包含非有限数值");
            nonzero |= value != 0;
            literal.add(Float.toString(value));
        }
        if (!nonzero) throw new ClientException("余弦检索不接受零向量");

        String vectorLiteral = literal.toString();
        return readTransaction != null
                ? readTransaction.execute(
                        status -> executeVectorSearch(collectionName, vectorLiteral, topK))
                : executeVectorSearch(collectionName, vectorLiteral, topK);
    }

    private List<Hit> executeVectorSearch(
            String collectionName, String vectorLiteral, int topK) {
        if (readTransaction != null && supportsHnswIterativeScan()) {
            jdbcTemplate.queryForObject(ENABLE_ITERATIVE_SCAN_SQL, String.class);
        }
        // 不先查全局向量 TopK 再在 Java 里过滤：先在内层 ann CTE 按 collection_name 走索引取候选，再外层过滤并兜底精确回退。
        List<Hit> rows =
                jdbcTemplate.query(
                        ANN_SEARCH_SQL,
                        HIT_ROW_MAPPER,
                        vectorLiteral,
                        collectionName,
                        vectorLiteral,
                        topK,
                        topK);
        int candidateLimit = annCandidateLimit(topK);
        if ((rows == null ? 0 : rows.size()) < topK
                && Boolean.TRUE.equals(
                        jdbcTemplate.queryForObject(
                                HAS_AT_LEAST_COLLECTION_VECTORS_SQL,
                                Boolean.class,
                                candidateLimit,
                                collectionName,
                                candidateLimit))) {
            return jdbcTemplate.query(
                    EXACT_SEARCH_SQL, HIT_ROW_MAPPER, collectionName, vectorLiteral, topK);
        }
        return rows == null ? List.of() : rows;
    }

    private boolean supportsHnswIterativeScan() {
        Boolean cached = iterativeScanSupported;
        if (cached != null) {
            return cached;
        }
        boolean supported;
        try {
            supported =
                    Boolean.TRUE.equals(
                            jdbcTemplate.queryForObject(SUPPORTS_ITERATIVE_SCAN_SQL, Boolean.class));
        } catch (RuntimeException ignored) {
            supported = false;
        }
        iterativeScanSupported = supported;
        return supported;
    }

    private static int annCandidateLimit(int topK) {
        return Math.min(
                ANN_MAX_CANDIDATES,
                Math.max(topK * ANN_CANDIDATE_MULTIPLIER, ANN_MIN_CANDIDATES));
    }
}
