package com.documind.repository.embedding;

import java.util.List;

/**
 * 统一向量计算服务接口（严格对齐 Ragent EmbeddingService）
 */
public interface EmbeddingService {

    /**
     * 对单个文本进行向量化（按指定的 modelId 路由）
     */
    List<Float> embed(String text, String modelId);

    /**
     * 批量文本向量化（按指定的 modelId 路由）
     */
    List<List<Float>> embedBatch(List<String> texts, String modelId);

    /** 向量所属的模型空间；无法提供模型配置时返回 null。 */
    default String modelSignature(String modelId) {
        return null;
    }
}
