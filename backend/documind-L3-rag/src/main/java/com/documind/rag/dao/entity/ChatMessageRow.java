package com.documind.rag.dao.entity;

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class ChatMessageRow extends ChatMessageDO {
    private String taskId;
    private String status;
    private String errorCode;
    private String errorMessage;
    private Integer vote;
}
