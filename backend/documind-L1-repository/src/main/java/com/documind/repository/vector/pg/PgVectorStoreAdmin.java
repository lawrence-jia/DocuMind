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
        int expected = spec != null && spec.getDimension() > 0 ? spec.getDimension() : ragVectorProperties.getDimension();
        requirePhysicalDimension(expected);
        String indexName = "idx_kv_embedding_hnsw";

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM pg_indexes WHERE schemaname = (SELECT n.nspname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE c.oid='t_knowledge_vector'::regclass) AND tablename='t_knowledge_vector' AND indexname = ?", Integer.class, indexName);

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

    /** PG 没有独立 Collection 实体；这里只检查共享物理存储就绪，业务归属由知识库状态管理。 */
    @Override
    public boolean vectorSpaceExists(VectorSpaceId spaceId) {
        if (spaceId == null || spaceId.getLogicalName() == null || spaceId.getLogicalName().isBlank()) return false;
        try {
            requirePhysicalDimension(ragVectorProperties.getDimension());
            return Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM pg_index i JOIN pg_class idx ON idx.oid=i.indexrelid
                    WHERE i.indrelid='t_knowledge_vector'::regclass AND idx.relname='idx_kv_embedding_hnsw' AND i.indisvalid)
                    """, Boolean.class));
        } catch (org.springframework.dao.DataAccessException | com.documind.foundation.exceptions.ServiceException e) { return false; }
    }

    private void requirePhysicalDimension(int expected) {
        var types = jdbcTemplate.queryForList("""
                SELECT format_type(atttypid,atttypmod) FROM pg_attribute
                WHERE attrelid='t_knowledge_vector'::regclass AND attname='embedding' AND NOT attisdropped
                """, String.class);
        if (expected != ragVectorProperties.getDimension() || types.size() != 1 || !types.get(0).equals("vector(" + expected + ")")) {
            throw new com.documind.foundation.exceptions.ServiceException("实际 embedding 列维度与模型/配置不一致，期望 vector(" + expected + ")，实际 " + types);
        }
    }

    @Override
    public void dropVectorSpace(String collectionName) {
        // PG 为共享表结构，按 collection_name 逻辑删除该空间的向量记录
        int deleted = jdbcTemplate.update("DELETE FROM t_knowledge_vector WHERE collection_name = ?", collectionName);
        log.info("已删除 collection={} 的残留向量行，count={}", collectionName, deleted);
    }
}
