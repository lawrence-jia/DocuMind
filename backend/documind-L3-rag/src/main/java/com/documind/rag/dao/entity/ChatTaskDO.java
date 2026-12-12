package com.documind.rag.dao.entity;

import lombok.Data;
import java.util.Date;

@Data
public class ChatTaskDO {
    private String id;
    private String userId;
    private String conversationId;
    private String requestId;
    private String requestFingerprint;
    private String kbId;
    private String userMessageId;
    private String assistantMessageId;
    private String status;
    private String errorCode;
    private String errorMessage;
    private Date deadlineAt;
    private Date finishedAt;
    private Date createTime;
    private Date updateTime;
}
