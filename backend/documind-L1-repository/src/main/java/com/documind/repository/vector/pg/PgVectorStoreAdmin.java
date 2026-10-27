package com.documind.repository.vector.pg;

import com.documind.repository.vector.VectorStoreAdmin;
import com.documind.repository.vector.config.RagVectorProperties;
import com.documind.repository.vector.model.VectorSpaceId;
import com.documind.repository.vector.model.VectorSpaceSpec;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * PostgreSQL + pgvector 向量空间管理实现
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "rag.vector.type", havingValue = "pg", matchIfMissing = true)
public class PgVectorStoreAdmin implements VectorStoreAdmin {

    private final JdbcTemplate jdbcTemplate;
    private final RagVectorProperties ragVectorProperties;

    @Override
    public void ensureVectorSpace(VectorSpaceSpec spec) {
        String indexName = "idx_kv_embedding_hnsw";

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM pg_indexes WHERE indexname = ?", Integer.class, indexName);

        if (count != null && count > 0) {
            log.debug("HNSW 索引已存在: {}", indexName);
            return;
        }

        int dimension = spec != null && spec.getDimension() > 0 ? spec.getDimension() : ragVectorProperties.getDimension();
        log.info("创建 pgvector HNSW 索引，维度: {}", dimension);
        jdbcTemplate.execute(String.format(
                "CREATE INDEX IF NOT EXISTS %s ON t_knowledge_vector USING hnsw (embedding vector_cosine_ops)",
                indexName));
    }

    @Override
    public boolean vectorSpaceExists(VectorSpaceId spaceId) {
        try {
            jdbcTemplate.queryForObject("SELECT COUNT(*) FROM t_knowledge_vector LIMIT 1", Integer.class);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public void dropVectorSpace(String collectionName) {
        // PG 为共享表结构，按 collection_name 逻辑删除该空间的向量记录
        int deleted = jdbcTemplate.update("DELETE FROM t_knowledge_vector WHERE collection_name = ?", collectionName);
        log.info("已删除 collection={} 的残留向量行，count={}", collectionName, deleted);
    }
}
