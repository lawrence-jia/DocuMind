package com.documind.kb.dao.entity;

import com.baomidou.mybatisplus.annotation.*;
import com.documind.foundation.database.JsonbTypeHandler;
import lombok.Data;
import java.util.Date;

@Data
@TableName(value = "t_knowledge_document_extraction", autoResultMap = true)
public class KnowledgeDocumentExtractionDO {
    @TableId(type = IdType.INPUT) private String id;
    private String docId;
    private String sourceKey;
    @TableField(typeHandler = JsonbTypeHandler.class) private String resultJson;
    private Date createTime;
}
