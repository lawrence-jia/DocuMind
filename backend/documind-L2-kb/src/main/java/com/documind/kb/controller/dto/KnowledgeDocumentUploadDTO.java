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

    /**
     * 分块策略，如 auto、heading、heuristic 或 recursive
     */
    private String chunkStrategy;

    /**
     * 分块参数JSON
     * 如 {"chunkSize":512,"overlapSize":128}
     */
    private String chunkConfig;

}
