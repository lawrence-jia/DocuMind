package com.documind.kb.controller.dto;

import lombok.Data;

@Data
public class KnowledgeDocumentUploadDTO {

    private String parserEngine;
    private String parserConfig;
    private String docFamilyId;
    private String supersedesDocId;

    /**
     * 来源类型：file / url
     */
    private String sourceType;

    /**
     * 来源位置（URL）
     */
    private String sourceLocation;

    /**
     * 是否开启定时拉取
     */
    private Boolean scheduleEnabled;

    /**
     * 定时表达式（cron）
     */
    private String scheduleCron;

    /** 旧客户端可省略此字段或传入 chunk。 */
    private String processMode;

    /**
     * 分块策略：fixed_size / structure_aware
     */
    private String chunkStrategy;

    /**
     * 分块参数JSON
     * 如 {"chunkSize":512,"overlapSize":128} 或 {"targetChars":1400,"maxChars":1800,"minChars":600,"overlapChars":0}
     */
    private String chunkConfig;

}
