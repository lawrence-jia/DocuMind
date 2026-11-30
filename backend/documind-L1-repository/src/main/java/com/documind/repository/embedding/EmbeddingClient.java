package com.documind.repository.embedding;

import com.documind.repository.embedding.config.AiModelProperties;

import java.util.List;

/**
 * 文本嵌入客户端接口（严格对齐 Ragent EmbeddingClient SPI 规范）
 */
public interface EmbeddingClient {

    /**
     * 服务提供商标识（例如 "ollama", "openai", "siliconflow"）
     */
    String provider();

    /**
     * 单个文本向量化
     */
    List<Float> embed(String text, AiModelProperties.ModelCandidate candidate);

    /**
     * 批量文本向量化
     */
    List<List<Float>> embedBatch(List<String> texts, AiModelProperties.ModelCandidate candidate);
}
