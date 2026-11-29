package com.documind.repository.chat;

import java.util.List;
/** Outbound model messages; image URLs are resolved only at this transport boundary. */
public record ChatMessage(Role role,String content,List<String> imageUrls) {
    public enum Role { SYSTEM, USER, ASSISTANT }
    public ChatMessage(Role role,String content){this(role,content,List.of());}
    public ChatMessage {
        if(role==null || content==null || content.isBlank())throw new IllegalArgumentException("模型消息的角色和正文不能为空");
        imageUrls=imageUrls==null?List.of():List.copyOf(imageUrls);
        if(imageUrls.size()>5 || !imageUrls.isEmpty() && role!=Role.USER)throw new IllegalArgumentException("图片只允许用于用户消息，最多 5 张");
    }
}
