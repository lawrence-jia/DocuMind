package com.documind.kb.dao.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 知识库文档定时刷新执行记录实体
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class KnowledgeDocumentScheduleExecDO {
    private String id;
    private String scheduleId;
    private String docId;
    private String kbId;
    private String status;
    private String message;
    private String lockToken;
    private Date deadline;
    private Date nextRunTime;
    private String oldFileUrl;
    private String candidateUrl;
    private Date startTime;
    private Date endTime;
    private String fileName;
    private Long fileSize;
    private String contentHash;
    private String etag;
    private String lastModified;
    private Date createTime;
    private Date updateTime;
}
