package com.documind.rag.controller.vo;

import com.documind.rag.prompt.RagCitation;
import java.util.Date;
import java.util.List;

public record ConversationMessageVO(String id, String conversationId, String role, String content,
                                    String thinkingContent, Integer thinkingDuration, Date createTime,
                                    Integer vote, List<RagCitation> sources, String taskId, String status,
                                    String errorCode, String errorMessage,
                                    List<com.documind.rag.attachment.AttachmentView> images, List<com.documind.rag.attachment.AttachmentView> attachments) { }
