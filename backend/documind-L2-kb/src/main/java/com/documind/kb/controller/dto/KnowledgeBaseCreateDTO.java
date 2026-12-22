package com.documind.kb.controller.dto;

import lombok.Data;

@Data
public class KnowledgeBaseCreateDTO {
    /**
     * 知识库名称
     */
    private String name;
    private Boolean vectorEnabled;
    private Boolean keywordEnabled;
    private String enrichmentConfig;
    private String fallbackPolicy;

    /**
     * 嵌入模型，如 qwen3-embedding:8b-fp16
     */
    private String embeddingModel;

    /**
     * 向量/文件空间名称，删除后不复用
     */
    private String collectionName;
}
