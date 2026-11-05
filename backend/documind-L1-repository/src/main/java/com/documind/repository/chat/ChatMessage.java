package com.documind.repository.chat;

/** 模型消息协议，不包含会话 DO、用户权限或知识库业务对象。 */
public record ChatMessage(Role role, String content) {
    public enum Role { SYSTEM, USER, ASSISTANT }
    public ChatMessage {
        if (role == null || content == null || content.isBlank()) throw new IllegalArgumentException("模型消息的角色和正文不能为空");
    }
}
