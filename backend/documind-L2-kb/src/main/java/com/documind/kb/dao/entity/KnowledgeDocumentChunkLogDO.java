package com.documind.kb.dao.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 知识库文档分块日志实体
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class KnowledgeDocumentChunkLogDO {
    private String id;
    private String docId;
    private Long taskVersion;
    private Date deadline;
    private String scheduleId;
    private String scheduleToken;
    private Boolean sourcePublished;
    private String status;
    private String stage;
    private String reprocessStage;
    private String chunkStrategy;
    private Long extractDuration;
    private Long chunkDuration;
    private Long embedDuration;
    private Long persistDuration;
    private Long totalDuration;
    private Integer chunkCount;
    private String errorMessage;
    private Date startTime;
    private Date endTime;
    private Date createTime;
    private Date updateTime;
    private String chunkingDiagnostics;
}
