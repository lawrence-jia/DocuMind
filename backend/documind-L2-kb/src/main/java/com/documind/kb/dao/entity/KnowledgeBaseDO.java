package com.documind.kb.dao.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@TableName(value="t_knowledge_base",autoResultMap=true)
public class KnowledgeBaseDO {
    @TableId(type = IdType.ASSIGN_ID)
    private String id;

    /**
     * 知识库名称
     */
    private String name;

    /**
     * 嵌入模型标识，如：qwen3-embedding:8b-fp16
     */
    private String embeddingModel;
    @Builder.Default private Boolean vectorEnabled=true;
    @Builder.Default private Boolean keywordEnabled=true;
    private String storageScopeId;
    @TableField(typeHandler=com.documind.foundation.database.JsonbTypeHandler.class)
    private String enrichmentConfig;

    /**
     * Milvus Collection 名称（创建后禁止修改）
     */
    private String collectionName;

    /** ready / initializing / failed；失败记录保留资源归属，可幂等重试初始化。 */
    @Builder.Default
    private String initStatus = "ready";
    private String initError;
    private Date nextInitTime;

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
}
