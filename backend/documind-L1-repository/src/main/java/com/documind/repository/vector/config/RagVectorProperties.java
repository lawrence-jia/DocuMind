package com.documind.repository.vector.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 向量存储底层配置
 */
@Data
@Component
@ConfigurationProperties(prefix = "rag.vector")
public class RagVectorProperties {

    /**
     * 向量数据库类型：pg (PostgreSQL pgvector) 或 milvus
     */
    private String type = "pg";

    /**
     * 向量维度，默认 1536（适配 OpenAI text-embedding-3-small 等）
     */
    private int dimension = 1536;
}
