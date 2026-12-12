package com.documind.kb.dao.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 知识库文档定时刷新任务实体
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class KnowledgeDocumentScheduleDO {
    private String id;
    private String docId;
    private String kbId;
    private String cronExpr;
    private Integer enabled;
    private Date nextRunTime;
    private Date lastRunTime;
    private Date lastSuccessTime;
    private String lastStatus;
    private String lastError;
    private String lastEtag;
    private String lastModified;
    private String lastContentHash;
    private String lockOwner;
    private Date lockUntil;
    private Date createTime;
    private Date updateTime;
}
