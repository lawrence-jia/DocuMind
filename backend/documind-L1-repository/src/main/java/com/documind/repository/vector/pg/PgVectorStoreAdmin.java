package com.documind.repository.vector.pg;

import com.documind.repository.vector.VectorStoreAdmin;
import com.documind.repository.vector.config.RagVectorProperties;
import com.documind.repository.vector.model.VectorSpaceId;
import com.documind.repository.vector.model.VectorSpaceSpec;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jooq.DSLContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import static com.documind.jooq.Tables.T_KNOWLEDGE_VECTOR;

/**
 * PostgreSQL + pgvector 向量空间管理实现
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "rag.vector.type", havingValue = "pg", matchIfMissing = true)
public class PgVectorStoreAdmin implements VectorStoreAdmin {

    private final DSLContext dsl;
    private final RagVectorProperties ragVectorProperties;

    @Override
    public void ensureVectorSpace(VectorSpaceSpec spec) {
        int expected = spec != null && spec.getDimension() > 0 ? spec.getDimension() : ragVectorProperties.getDimension();
        requirePhysicalDimension(expected);
        if (hasEmbeddingIndex()) {
            return;
        }

        log.info("创建 pgvector partial HNSW 索引，维度: {}", expected);
        dsl.execute(
                "CREATE INDEX IF NOT EXISTS idx_kv_embedding_serving ON t_knowledge_vector USING hnsw (embedding vector_cosine_ops) WHERE serving_eligible = TRUE AND embedding IS NOT NULL");
    }

    /** PG 没有独立 Collection 实体；这里只检查共享物理存储就绪，业务归属由知识库状态管理。 */
    @Override
    public boolean vectorSpaceExists(VectorSpaceId spaceId) {
        if (spaceId == null || spaceId.getLogicalName() == null || spaceId.getLogicalName().isBlank()) {
            return false;
        }
        try {
            requirePhysicalDimension(ragVectorProperties.getDimension());
            return hasEmbeddingIndex();
        } catch (org.springframework.dao.DataAccessException
                | org.jooq.exception.DataAccessException
                | com.documind.foundation.exceptions.ServiceException e) {
            return false;
        }
    }

    private boolean hasEmbeddingIndex() {
        Boolean exists = dsl.resultQuery("""
                SELECT EXISTS(
                    SELECT 1 FROM pg_index i
                    JOIN pg_class idx ON idx.oid=i.indexrelid
                    JOIN pg_am am ON am.oid=idx.relam
                    JOIN pg_attribute a ON a.attrelid=i.indrelid AND a.attnum=i.indkey[0]
                    WHERE i.indrelid='t_knowledge_vector'::regclass AND i.indisvalid
                      AND am.amname='hnsw' AND a.attname='embedding'
                )
                """).fetchOne(0, Boolean.class);
        return Boolean.TRUE.equals(exists);
    }

    public void requirePhysicalDimension(int expected) {
        var types = dsl.fetch("""
                SELECT format_type(atttypid,atttypmod) FROM pg_attribute
                WHERE attrelid IN ('t_knowledge_vector'::regclass, 't_retrieval_patch'::regclass)
                  AND attname='embedding' AND NOT attisdropped
                """).into(String.class);
        if (expected != ragVectorProperties.getDimension() || types.size() != 2 || types.stream().anyMatch(t -> !t.equals("vector(" + expected + ")"))) {
            throw new com.documind.foundation.exceptions.ServiceException(
                    "实际 embedding 列维度与模型/配置不一致，期望 vector(" + expected + ")，实际 " + types);
        }
    }

    @Override
    public void dropVectorSpace(String collectionName) {
        int deleted = dsl.deleteFrom(T_KNOWLEDGE_VECTOR)
                .where(T_KNOWLEDGE_VECTOR.COLLECTION_NAME.eq(collectionName))
                .execute();
        log.info("已删除 collection={} 的残留向量行，count={}", collectionName, deleted);
    }
}
