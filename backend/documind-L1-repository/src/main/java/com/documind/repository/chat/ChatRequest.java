package com.documind.repository.chat;

import java.util.List;

/** 只接收服务器配置的模型 ID，不接受浏览器传来的模型地址或 API Key。 */
public record ChatRequest(String modelId, List<ChatMessage> messages, int maxOutputTokens, Double temperature,
                          String reasoningEffort) {
    public ChatRequest {
        if (modelId == null || modelId.isBlank()) throw new IllegalArgumentException("Chat 模型 ID 不能为空");
        if (messages == null || messages.isEmpty()) throw new IllegalArgumentException("模型消息不能为空");
        if (maxOutputTokens < 1) throw new IllegalArgumentException("输出 Token 上限必须大于 0");
        messages = List.copyOf(messages);
    }

    public ChatRequest(String modelId, List<ChatMessage> messages, int maxOutputTokens, Double temperature) {
        this(modelId, messages, maxOutputTokens, temperature, null);
    }

    public ChatRequest(String modelId, List<ChatMessage> messages, int maxOutputTokens) {
        this(modelId, messages, maxOutputTokens, null);
    }
}
