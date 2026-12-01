package com.documind.kb.dao.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

@Data
@TableName("t_knowledge_data_source")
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
