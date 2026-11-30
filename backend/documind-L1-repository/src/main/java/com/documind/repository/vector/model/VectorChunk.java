package com.documind.repository.vector.model;

import lombok.Builder;

import java.util.Map;

/**
 * 向量切片数据载体（数据平面不可变对象）
 *
 * @param chunkId   分块唯一标识（与关系库 t_knowledge_chunk.id 一致）
 * @param index     文档内序号（从 0 开始）
 * @param content   切片原始正文（用于召回后回填 LLM 上下文）
 * @param metadata  扩展元数据（doc_id, source_file 等，写入 JSONB）
 * @param embedding 计算好的向量数组
 */
@Builder
public record VectorChunk(
        String chunkId,
        int index,
        String content,
        Map<String, Object> metadata,
        float[] embedding
) {
    public VectorChunk {
        if (chunkId == null || chunkId.isBlank()) {
            throw new IllegalArgumentException("chunkId 不能为空");
        }
        if (content == null) {
            throw new IllegalArgumentException("content 不能为 null，chunkId=" + chunkId);
        }
        if (embedding == null || embedding.length == 0) {
            throw new IllegalArgumentException("embedding 不能为空，chunkId=" + chunkId);
        }
        metadata = metadata == null || metadata.isEmpty() ? Map.of() : Map.copyOf(metadata);
    }

    public int dimension() {
        return embedding.length;
    }
}
