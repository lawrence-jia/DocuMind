package com.documind.rag.dao.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.util.Date;

@Data
@TableName("t_chat_task")
public class ChatTaskDO {
    @TableId(type = IdType.ASSIGN_ID)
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
