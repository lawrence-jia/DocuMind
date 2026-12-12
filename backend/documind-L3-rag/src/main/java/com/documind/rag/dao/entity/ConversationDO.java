package com.documind.rag.dao.entity;

import lombok.Data;
import java.util.Date;

@Data
public class ConversationDO {
    private String id;
    private String conversationId;
    private String userId;
    private String title;
    private Date lastTime;
    private Date createTime;
    private Date updateTime;
    private Integer deleted;
}
