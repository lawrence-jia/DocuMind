package com.documind.kb.controller.vo;

import lombok.Data;

import java.time.OffsetDateTime;
import java.time.LocalDateTime;

@Data
public class KnowledgeDocumentVO {

    /**
     * 文档唯一标识
     */
    private String id;

    /**
     * 知识库ID
     */
    private String kbId;

    /**
     * 文档名称
     */
    private String docName;

    private Long publishedParseVersion;
    private String parseFingerprint;
    private String chunkFingerprint;
    private String indexFingerprint;
    private String publishedConfig;
    private OffsetDateTime missingSince;
    private String duplicateOfDocId;

    public String getReconciliationStatus() {
        if (missingSince == null) return null;
        if ("archived".equals(lifecycleStatus)) return "archived";
        return "active".equals(lifecycleStatus) ? "missing_pending" : null;
    }
    private String docFamilyId;
    private String versionLabel;
    private String supersedesDocId;
    private String lifecycleStatus;
    private OffsetDateTime effectiveFrom;
    private OffsetDateTime effectiveTo;
    private Integer authorityTier;

    private String parserEngine;
    private String parserConfig;

    /**
     * 来源类型
     */
    private String sourceType;

    /**
     * 来源位置
     */
    private String sourceLocation;

    private String dataSourceId;

    /**
     * 是否开启定时拉取
     */
    private Integer scheduleEnabled;

    /**
     * 定时表达式
     */
    private String scheduleCron;

    /**
     * 是否启用
     */
    private Boolean enabled;

    /**
     * 切片数量
     */
    private Integer chunkCount;

    /**
     * 文件URL
     */
    private String fileUrl;

    /**
     * 文件类型
     */
    private String fileType;

    /**
     * 文件大小（字节）
     */
    private Long fileSize;

    private String fileHash;

    /**
     * 分块策略
     */
    private String chunkStrategy;

    /**
     * 分块参数配置（JSON）
     */
    private String chunkConfig;

    /**
     * 状态（如：解析中、已解析、解析失败等）
     */
    private String status;

    /**
     * 创建人
     */
    private String createdBy;

    /**
     * 更新人
     */
    private String updatedBy;

    /**
     * 创建时间
     */
    private LocalDateTime createTime;

    /**
     * 更新时间
     */
    private LocalDateTime updateTime;

    /**
     * 是否存在被手工编辑过的分块（基于 chunk.updateTime > chunk.createTime 推断）
     * 仅查询时填充，不持久化。重新分块会将该状态清零
     */
    private Boolean chunksEdited;
    private String chunkingDiagnostics;
    private String processingStage;
    private Integer pendingSubtasksCount;
    private String summary;
    private String processingErrors,summaryProfile;
}
