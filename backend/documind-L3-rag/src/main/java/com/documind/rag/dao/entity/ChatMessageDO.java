package com.documind.rag.dao.entity;

import com.baomidou.mybatisplus.annotation.*;
import com.documind.foundation.database.JsonbTypeHandler;
import lombok.Data;
import java.util.Date;

@Data
@TableName(value = "t_message", autoResultMap = true)
public class ChatMessageDO {
    @TableId(type = IdType.ASSIGN_ID)
    private String id;
    private String conversationId;
    private String userId;
    private String role;
    private String content;
    private String thinkingContent;
    private Integer thinkingDuration;
    @TableField(typeHandler = JsonbTypeHandler.class)
    private String sources;
    @TableField(typeHandler = JsonbTypeHandler.class)
    private String images;
    @TableField(typeHandler = JsonbTypeHandler.class)
    private String attachments;
    private Date createTime;
    private Date updateTime;
    @TableLogic
    private Integer deleted;
}
