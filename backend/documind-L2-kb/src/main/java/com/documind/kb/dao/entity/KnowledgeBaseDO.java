package com.documind.kb.dao.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class KnowledgeBaseDO {
    private String id;
    private String name;
    private String embeddingModel;
    @Builder.Default private Boolean vectorEnabled = true;
    @Builder.Default private Boolean keywordEnabled = true;
    private String storageScopeId;
    private String enrichmentConfig;
    @Builder.Default private String fallbackPolicy = "STRICT_ABSTAIN";
    private String collectionName;
    @Builder.Default private String initStatus = "ready";
    private String initError;
    private Date nextInitTime;
    private String createdBy;
    private String updatedBy;
    private Date createTime;
    private Date updateTime;
    private Integer deleted;
}
