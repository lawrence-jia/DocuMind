package com.documind.repository.vector.pg;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.documind.repository.vector.VectorStoreService;
import com.documind.repository.vector.model.VectorChunk;
import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.exceptions.ServiceException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * PostgreSQL + pgvector 向量仓储，负责已计算向量的持久化，不调用 Embedding 模型。
 *
 * <p>所有知识库共享 t_knowledge_vector，通过 collection_name 做逻辑隔离；
 * id 沿用关系表分块主键，metadata.doc_id 标明所属文档。
 *
 * <p>JdbcTemplate 会参与调用方在同一 DataSource 上开启的 Spring 事务。
 * 本类不自行吞掉 SQL 异常，保证上层可以同时回滚分块正文、向量与计数；
 * 单独直接调用本类且没有外层事务时，不能据此认为多次 SQL 自动具备整体原子性。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "rag.vector.type", havingValue = "pg", matchIfMissing = true)
public class PgVectorStoreService implements VectorStoreService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    @Override
    public String knownModelSignature(String collectionName) {
        return jdbcTemplate.query("""
                SELECT metadata->>'embedding_model_signature' FROM t_knowledge_vector
                WHERE collection_name = ? AND metadata ?? 'embedding_model_signature'
                LIMIT 1
                """, rs -> rs.next() ? rs.getString(1) : null, collectionName);
    }

    private void requireCompatibleModel(String collectionName, VectorChunk chunk) {
        Object signature = chunk.metadata().get("embedding_model_signature");
        if (signature == null) return;
        String known = knownModelSignature(collectionName);
        if (known != null && !known.equals(signature)) {
            throw new ClientException("知识库已有不同 Embedding 模型配置生成的向量，请恢复原配置或使用新的知识库");
        }
    }

    /**
     * 【业务流程: 批量向量数据持久化】
     * 采用底层 JdbcTemplate 进行 BatchUpdate 批处理，
     * 通过 ?::jsonb 与 ?::vector 原生绑定类型转换，确保高并发写入性能与 SQL 防注入。
     */
    @Override
    public void indexDocumentChunks(String collectionName, String docId, List<VectorChunk> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return;
        }

        requireCompatibleModel(collectionName, chunks.get(0));
        // ?::jsonb / ?::vector 是 PostgreSQL 的显式类型转换。
        // 参数使用 PreparedStatement 绑定，不把正文、元数据或向量直接拼进 SQL。
        jdbcTemplate.batchUpdate(
                "INSERT INTO t_knowledge_vector (id, collection_name, content, metadata, embedding) " +
                        "VALUES (?, ?, ?, ?::jsonb, ?::vector)",
                chunks, chunks.size(), (ps, chunk) -> {
                    ps.setString(1, chunk.chunkId());
                    ps.setString(2, collectionName);
                    ps.setString(3, chunk.content());
                    ps.setString(4, buildMetadataJson(docId, chunk));
                    ps.setString(5, toVectorLiteral(chunk.embedding()));
                });

        log.info("批量写入向量到 PostgreSQL，collectionName={}, docId={}, count={}",
                collectionName, docId, chunks.size());
    }

    /** 按“知识库空间 + 文档”清理索引；metadata->>'doc_id' 从 JSONB 中提取文本用于比较。 */
    @Override
    public void deleteDocumentVectors(String collectionName, String docId) {
        int deleted = jdbcTemplate.update(
                "DELETE FROM t_knowledge_vector WHERE collection_name = ? AND metadata->>'doc_id' = ?",
                collectionName, docId);
        log.info("删除文档向量，collectionName={}, docId={}, deleted={}", collectionName, docId, deleted);
    }

    /**
     * 只删除指定空间内的块，用于真正删除资源；启停操作不得调用本方法。
     * 即使 chunkId 为全局主键，也保留 Collection 条件作为隔离边界。
     * 无匹配记录时自然影响 0 行，重复删除/清理仍然安全；真实 SQL 异常则交给上层回滚。
     */
    @Override
    public void deleteChunkById(String collectionName, String chunkId) {
        jdbcTemplate.update("DELETE FROM t_knowledge_vector WHERE collection_name = ? AND id = ?",
                collectionName, chunkId);
    }

    /** 批量清理也遵守相同空间限制；空列表直接返回，避免生成无效的 IN ()。 */
    @Override
    public void deleteChunksByIds(String collectionName, List<String> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) {
            return;
        }
        // 动态拼接的只有问号数量，不包含任何业务值。
        // SQL 第一项参数是 collection_name，其后才是 IN 中的各个 chunkId，顺序必须一致。
        String placeholders = chunkIds.stream().map(id -> "?").collect(java.util.stream.Collectors.joining(", "));
        java.util.ArrayList<Object> params = new java.util.ArrayList<>();
        params.add(collectionName);
        params.addAll(chunkIds);
        int deleted = jdbcTemplate.update(
                "DELETE FROM t_knowledge_vector WHERE collection_name = ? AND id IN (" + placeholders + ")",
                params.toArray());
        log.info("批量删除 chunk 向量，collectionName={}, count={}, deleted={}",
                collectionName, chunkIds.size(), deleted);
    }

    /**
     * 同一块索引的安全 upsert：不存在则插入，已存在则更新正文、元数据和 embedding。
     *
     * <p>ON CONFLICT (id) 处理全局主键冲突；EXCLUDED 表示本次准备插入的新行。
     * DO UPDATE 后的 WHERE 约束“旧行与新行属于同一空间、同一文档”，
     * 防止外部传错 ID 后，把另一个文档/知识库的向量悄悄迁移过来。
     * 归属信息缺失也不会自动视为可覆盖，应由专门的数据修复流程处理。
     */
    @Override
    public void updateChunk(String collectionName, String docId, VectorChunk chunk) {
        requireCompatibleModel(collectionName, chunk);
        int updated = jdbcTemplate.update(
                "INSERT INTO t_knowledge_vector (id, collection_name, content, metadata, embedding) " +
                        "VALUES (?, ?, ?, ?::jsonb, ?::vector) " +
                        "ON CONFLICT (id) DO UPDATE SET " +
                        "content = EXCLUDED.content, " +
                        "metadata = EXCLUDED.metadata, " +
                        "embedding = EXCLUDED.embedding " +
                        "WHERE t_knowledge_vector.collection_name = EXCLUDED.collection_name " +
                        "AND t_knowledge_vector.metadata->>'doc_id' = EXCLUDED.metadata->>'doc_id'",
                chunk.chunkId(),
                collectionName,
                chunk.content(),
                buildMetadataJson(docId, chunk),
                toVectorLiteral(chunk.embedding())
        );
        // 插入或允许的更新都会影响 1 行；冲突但归属条件不成立时 PostgreSQL 返回 0。
        // 将其转成运行时异常，让调用方事务连同已经更新的分块正文/状态一并回滚。
        if (updated != 1) {
            throw new ServiceException("向量 ID 已被其他知识库或文档占用");
        }
    }

    /**
     * 复制传入元数据，避免修改可能不可变的 Map；用当前调用的 docId/index 覆盖保留键。
     * 序列化失败不能用空 JSON 代替，否则后续按文档清理将找不到这些向量。
     */
    private String buildMetadataJson(String docId, VectorChunk chunk) {
        Map<String, Object> meta = new LinkedHashMap<>(chunk.metadata());
        meta.put("doc_id", docId);
        meta.put("chunk_index", chunk.index());
        try {
            return objectMapper.writeValueAsString(meta);
        } catch (Exception e) {
            throw new RuntimeException("向量元数据序列化失败", e);
        }
    }

    /**
     * 将 float[] 转成 pgvector 可读取的文本格式，例如 [0.1,0.2,0.3]，再作为绑定参数转换。
     * 这里不计算向量或做维度补齐；调用方的向量化服务和数据库列负责相应校验。
     */
    private String toVectorLiteral(float[] embedding) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < embedding.length; i++) {
            if (i > 0) sb.append(",");
            sb.append(embedding[i]);
        }
        return sb.append("]").toString();
    }
}
