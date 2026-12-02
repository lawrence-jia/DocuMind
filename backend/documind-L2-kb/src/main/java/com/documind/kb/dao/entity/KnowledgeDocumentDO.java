package com.documind.kb.dao.entity;

import com.baomidou.mybatisplus.annotation.*;
import com.documind.foundation.database.JsonbTypeHandler;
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
// autoResultMap 为 true，查询的时候才能走 TypeHandler
@TableName(value = "t_knowledge_document", autoResultMap = true)
public class KnowledgeDocumentDO {

    @TableId(type = IdType.ASSIGN_ID)
    private String id;

    /**
     * 所属知识库 ID
     */
    private String kbId;

    /**
     * 文档名称
     */
    private String docName;

    private String parserEngine;
    @TableField(typeHandler = JsonbTypeHandler.class)
    private String parserConfig;

    /**
     * 来源类型：file / url
     */
    private String sourceType;

    /**
     * 来源位置（URL）
     */
    private String sourceLocation;

    private String dataSourceId;

    /**
     * 是否开启定时拉取：1-启用，0-禁用
     */
    private Integer scheduleEnabled;

    /**
     * 定时表达式（cron）
     */
    private String scheduleCron;

    /**
     * 是否启用：1-启用，0-禁用
     */
    private Integer enabled;

    /**
     * 分块数（chunk 数量）
     */
    private Integer chunkCount;

    /**
     * 文件地址（存 OSS / NFS 等路径）
     */
    private String fileUrl;

    /**
     * 文件类型：pdf / markdown / docx 等
     */
    private String fileType;

    /**
     * 文件大小（单位字节）
     */
    private Long fileSize;

    private String fileHash;

    /**
     * 处理模式：chunk / pipeline
     * - chunk: 使用分块策略直接分块
     * - pipeline: 历史记录，保存分块配置后切换为 chunk
     */
    private String processMode;

    /**
     * 分块策略
     * 仅在 processMode=chunk 时有效
     */
    private String chunkStrategy;

    /**
     * 分块参数配置（JSON）
     * 仅在 processMode=chunk 时有效
     */
    @TableField(typeHandler = JsonbTypeHandler.class)
    private String chunkConfig;

    /**
     * 状态：
     * - pending：待向量化
     * - running：向量化中
     * - failed：向量化失败
     * - success：向量化完成
     */
    private String status;

    /** 当前分块任务及其单调递增版本；旧任务不得发布到新版本。 */
    private String chunkTaskId;
    private Long chunkVersion;

    /** 当前对外服务的分块版本。 */
    private Long publishedParseVersion;

    private String parseFingerprint;
    private String chunkFingerprint;
    private String indexFingerprint;
    @TableField(typeHandler = JsonbTypeHandler.class)
    private String publishedConfig;
    private OffsetDateTime missingSince;

    private String docFamilyId;
    private String versionLabel;
    private String supersedesDocId;
    private String lifecycleStatus;
    private OffsetDateTime effectiveFrom;
    private OffsetDateTime effectiveTo;
    private Integer authorityTier;

    /**
     * 创建人
     */
    private String createdBy;

    /**
     * 修改人
     */
    private String updatedBy;

    @TableField(fill = FieldFill.INSERT)
    private Date createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private Date updateTime;

    /**
     * 是否删除：0-正常，1-删除
     */
    @TableLogic
    private Integer deleted;
    @com.baomidou.mybatisplus.annotation.TableField(typeHandler=com.documind.foundation.database.JsonbTypeHandler.class)
    private String chunkingDiagnostics;
    private String processingStage;
    private Integer pendingSubtasksCount;
    private String summary;
    @com.baomidou.mybatisplus.annotation.TableField(typeHandler=com.documind.foundation.database.JsonbTypeHandler.class) private String processingErrors;
    @com.baomidou.mybatisplus.annotation.TableField(typeHandler=com.documind.foundation.database.JsonbTypeHandler.class) private String summaryProfile;
    @com.baomidou.mybatisplus.annotation.TableField(typeHandler=com.documind.foundation.database.JsonbTypeHandler.class) private String processingConfig;
}
