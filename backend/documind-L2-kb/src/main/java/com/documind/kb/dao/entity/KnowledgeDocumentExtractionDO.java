package com.documind.kb.dao.entity;

import lombok.Data;
import java.util.Date;

@Data
public class KnowledgeDocumentExtractionDO {
    private String id;
    private String docId;
    private String sourceKey;
    private String resultJson;
    private Date createTime;
}
