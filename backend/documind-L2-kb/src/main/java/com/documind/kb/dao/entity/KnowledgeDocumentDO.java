package com.documind.kb.dao.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;
import java.util.Date;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class KnowledgeDocumentDO {
    private String id;
    private String kbId;
    private String docName;
    private String parserEngine;
    private String parserConfig;
    private String sourceType;
    private String sourceLocation;
    private String dataSourceId;
    private Integer scheduleEnabled;
    private String scheduleCron;
    private Integer enabled;
    private Integer chunkCount;
    private String fileUrl;
    private String fileType;
    private Long fileSize;
    private String fileHash;
    private String chunkStrategy;
    private String chunkConfig;
    private String status;
    private String chunkTaskId;
    private Long chunkVersion;
    private Long publishedParseVersion;
    private String parseFingerprint;
    private String chunkFingerprint;
    private String indexFingerprint;
    private String publishedConfig;
    private OffsetDateTime missingSince;
    private String docFamilyId;
    private String versionLabel;
    private String supersedesDocId;
    private String lifecycleStatus;
    private OffsetDateTime effectiveFrom;
    private OffsetDateTime effectiveTo;
    private Integer authorityTier;
    private String createdBy;
    private String updatedBy;
    private Date createTime;
    private Date updateTime;
    private Integer deleted;
    private String chunkingDiagnostics;
    private String processingStage;
    private Integer pendingSubtasksCount;
    private String summary;
    private String processingErrors;
    private String summaryProfile;
    private String processingConfig;
}
