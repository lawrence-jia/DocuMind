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

    /**
     * 在线查询批量向量化：默认回退到 {@link #embedBatch(List, String)}，动态批处理实现可跨请求合批。
     */
    default List<List<Float>> embedQueries(List<String> texts, String modelId) {
        return embedBatch(texts, modelId);
    }

    /** 向量所属的模型空间；无法提供模型配置时返回 null。 */
    default String modelSignature(String modelId) {
        return null;
    }
}
