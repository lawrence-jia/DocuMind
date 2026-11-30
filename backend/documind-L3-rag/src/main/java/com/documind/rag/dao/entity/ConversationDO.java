package com.documind.rag.dao.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.util.Date;

@Data
@TableName("t_conversation")
public class ConversationDO {
    @TableId(type = IdType.ASSIGN_ID)
    private String id;
    private String conversationId;
    private String userId;
    private String title;
    private Date lastTime;
    private Date createTime;
    private Date updateTime;
    @TableLogic
    private Integer deleted;
}
