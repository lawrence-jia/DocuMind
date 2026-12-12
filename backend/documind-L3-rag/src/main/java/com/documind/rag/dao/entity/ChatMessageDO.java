package com.documind.rag.dao.entity;

import lombok.Data;
import java.util.Date;

@Data
public class ChatMessageDO {
    private String id;
    private String conversationId;
    private String userId;
    private String role;
    private String content;
    private String sources;
    private String images;
    private String attachments;
    private Date createTime;
    private Date updateTime;
    private Integer deleted;
}
