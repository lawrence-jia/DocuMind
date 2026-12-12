package com.documind.kb.dao.entity;

import lombok.Data;

import java.time.OffsetDateTime;

@Data
public class KnowledgeDataSourceDO {
    private String id;
    private String kbId;
    private String name;
    private String kind;
    private String addresses;
    private Integer intervalMinutes;
    private Boolean paused;
    private OffsetDateTime nextSyncAt;
    private OffsetDateTime createTime;
}
