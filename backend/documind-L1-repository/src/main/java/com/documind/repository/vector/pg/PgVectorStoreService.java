package com.documind.repository.vector.pg;

import com.documind.foundation.database.JooqPgSupport;
import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.exceptions.ServiceException;
import com.documind.repository.vector.VectorStoreService;
import com.documind.repository.vector.model.VectorChunk;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jooq.DSLContext;
import org.jooq.Query;
import org.jooq.impl.DSL;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.documind.jooq.Tables.T_KNOWLEDGE_VECTOR;

/**
 * PostgreSQL + pgvector 向量仓储，负责已计算向量的持久化，不调用 Embedding 模型。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "rag.vector.type", havingValue = "pg", matchIfMissing = true)
public class PgVectorStoreService implements VectorStoreService {

    private final DSLContext dsl;
    private final ObjectMapper objectMapper;

    @Override
    public String knownModelSignature(String collectionName) {
        return dsl.select(DSL.field("{0}->>'embedding_model_signature'", String.class, T_KNOWLEDGE_VECTOR.METADATA))
                .from(T_KNOWLEDGE_VECTOR)
                .where(T_KNOWLEDGE_VECTOR.COLLECTION_NAME.eq(collectionName))
                .and(DSL.condition("{0} ?? 'embedding_model_signature'", T_KNOWLEDGE_VECTOR.METADATA))
                .limit(1)
                .fetchOne(0, String.class);
    }

    private void requireCompatibleModel(String collectionName, VectorChunk chunk) {
        Object signature = chunk.metadata().get("embedding_model_signature");
        if (signature == null) {
            return;
        }
        String known = knownModelSignature(collectionName);
        if (known != null && !known.equals(signature)) {
            throw new ClientException("知识库已有不同 Embedding 模型配置生成的向量，请恢复原配置或使用新的知识库");
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void indexDocumentChunks(String collectionName, String docId, List<VectorChunk> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return;
        }
        requireCompatibleModel(collectionName, chunks.get(0));
        List<Query> batch = new ArrayList<>(chunks.size());
        for (VectorChunk chunk : chunks) {
            batch.add(dsl.insertInto(
                            T_KNOWLEDGE_VECTOR,
                            T_KNOWLEDGE_VECTOR.ID,
                            T_KNOWLEDGE_VECTOR.COLLECTION_NAME,
                            T_KNOWLEDGE_VECTOR.CONTENT,
                            T_KNOWLEDGE_VECTOR.METADATA,
                            T_KNOWLEDGE_VECTOR.EMBEDDING)
                    .values(
                            DSL.val(chunk.chunkId()),
                            DSL.val(collectionName),
                            DSL.val(chunk.content()),
                            DSL.val(JooqPgSupport.jsonb(buildMetadataJson(docId, chunk))),
                            JooqPgSupport.vectorCast(toVectorLiteral(chunk.embedding()))));
        }
        dsl.batch(batch).execute();
        log.info("批量写入向量到 PostgreSQL，collectionName={}, docId={}, count={}",
                collectionName, docId, chunks.size());
    }

    @Override
    public void deleteDocumentVectors(String collectionName, String docId) {
        int deleted = dsl.deleteFrom(T_KNOWLEDGE_VECTOR)
                .where(T_KNOWLEDGE_VECTOR.COLLECTION_NAME.eq(collectionName))
                .and(DSL.field("{0}->>'doc_id'", String.class, T_KNOWLEDGE_VECTOR.METADATA).eq(docId))
                .execute();
        log.info("删除文档向量，collectionName={}, docId={}, deleted={}", collectionName, docId, deleted);
    }

    @Override
    public void deleteChunkById(String collectionName, String chunkId) {
        dsl.deleteFrom(T_KNOWLEDGE_VECTOR)
                .where(T_KNOWLEDGE_VECTOR.COLLECTION_NAME.eq(collectionName))
                .and(T_KNOWLEDGE_VECTOR.ID.eq(chunkId))
                .execute();
    }

    @Override
    public void deleteChunksByIds(String collectionName, List<String> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) {
            return;
        }
        int deleted = dsl.deleteFrom(T_KNOWLEDGE_VECTOR)
                .where(T_KNOWLEDGE_VECTOR.COLLECTION_NAME.eq(collectionName))
                .and(T_KNOWLEDGE_VECTOR.ID.in(chunkIds))
                .execute();
        log.info("批量删除 chunk 向量，collectionName={}, count={}, deleted={}",
                collectionName, chunkIds.size(), deleted);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void updateChunk(String collectionName, String docId, VectorChunk chunk) {
        requireCompatibleModel(collectionName, chunk);
        int updated = dsl.insertInto(
                        T_KNOWLEDGE_VECTOR,
                        T_KNOWLEDGE_VECTOR.ID,
                        T_KNOWLEDGE_VECTOR.COLLECTION_NAME,
                        T_KNOWLEDGE_VECTOR.CONTENT,
                        T_KNOWLEDGE_VECTOR.METADATA,
                        T_KNOWLEDGE_VECTOR.EMBEDDING)
                .values(
                        DSL.val(chunk.chunkId()),
                        DSL.val(collectionName),
                        DSL.val(chunk.content()),
                        DSL.val(JooqPgSupport.jsonb(buildMetadataJson(docId, chunk))),
                        JooqPgSupport.vectorCast(toVectorLiteral(chunk.embedding())))
                .onConflict(T_KNOWLEDGE_VECTOR.ID)
                .doUpdate()
                .set(T_KNOWLEDGE_VECTOR.CONTENT, DSL.excluded(T_KNOWLEDGE_VECTOR.CONTENT))
                .set(T_KNOWLEDGE_VECTOR.METADATA, DSL.excluded(T_KNOWLEDGE_VECTOR.METADATA))
                .set(DSL.field(DSL.name("embedding"), String.class), DSL.field("EXCLUDED.embedding", String.class))
                .where(T_KNOWLEDGE_VECTOR.COLLECTION_NAME.eq(DSL.excluded(T_KNOWLEDGE_VECTOR.COLLECTION_NAME)))
                .and(DSL.field("{0}->>'doc_id'", String.class, T_KNOWLEDGE_VECTOR.METADATA)
                        .eq(DSL.field("{0}->>'doc_id'", String.class, DSL.excluded(T_KNOWLEDGE_VECTOR.METADATA))))
                .execute();
        if (updated != 1) {
            throw new ServiceException("向量 ID 已被其他知识库或文档占用");
        }
    }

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

    private String toVectorLiteral(float[] embedding) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < embedding.length; i++) {
            if (i > 0) sb.append(",");
            sb.append(embedding[i]);
        }
        return sb.append("]").toString();
    }
}
