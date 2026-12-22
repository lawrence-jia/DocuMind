package com.documind.kb.controller.vo;

import lombok.Data;

import java.util.Date;

@Data
public class KnowledgeBaseVO {
    private Boolean vectorEnabled;
    private Boolean keywordEnabled;
    private String enrichmentConfig;
    private String fallbackPolicy;
    /** 资源状态及最近初始化失败原因。 */
    private String initStatus;
    private String initError;

    /**
     * 知识库ID
     */
    private String id;

    /**
     * 知识库名称
     */
    private String name;

    /**
     * 嵌入模型标识
     */
    private String embeddingModel;

    /**
     * Milvus Collection 名称
     */
    private String collectionName;

    /**
     * 文档数量
     */
    private Long documentCount;

    /**
     * 创建人
     */
    private String createdBy;

    /**
     * 创建时间
     */
    private Date createTime;

    /**
     * 更新时间
     */
    private Date updateTime;
}
