package com.documind.kb.dao.entity;

import lombok.Data;

import java.time.OffsetDateTime;

@Data
public class KnowledgeDataSourceRunDO {
    private String id;
    private String sourceId;
    private String trigger;
    private String status;
    private OffsetDateTime createTime;
    private OffsetDateTime startedAt;
    private OffsetDateTime finishedAt;
    private Integer imported;
    private Integer updated;
    private Integer skipped;
    private Integer failed;
    private String message;
}
