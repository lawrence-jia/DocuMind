package com.documind.rag.attachment;

import lombok.Data;

import java.util.Date;

@Data
public class ChatAttachmentDO {
    private String id;
    private String userId;
    private String conversationId;
    private String messageId;
    private String name;
    private String fileType;
    private String mimeType;
    private Long size;
    private String fileHash;
    private String resourceRef;
    private String kind;
    private String status;
    private String extractionJson;
    private String errorMessage;
    private Date expiresAt;
    private Date createTime;
    private Date updateTime;
}
