package com.documind.repository.embedding;

import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.foundation.exceptions.ServiceException;

import java.util.List;

/**
 * 文本嵌入客户端接口（严格对齐 Ragent EmbeddingClient SPI 规范）
 */
public interface EmbeddingClient {

    final class RateLimited extends ServiceException {
        public final int retryAfterSeconds;

        public RateLimited(String provider, String retryAfter) {
            super(provider + " 向量化请求失败: HTTP 429");
            retryAfterSeconds = retryAfter != null && retryAfter.matches("[0-9]{1,9}")
                    ? Integer.parseInt(retryAfter) : 0;
        }
    }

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

    record Batch(List<List<Float>> vectors, int tokens) {}

    /** 没有上报用量的提供方保留入库时的估算值。 */
    default Batch embedWithUsage(List<String> texts, AiModelProperties.ModelCandidate candidate) {
        return new Batch(embedBatch(texts, candidate), 0);
    }
}
