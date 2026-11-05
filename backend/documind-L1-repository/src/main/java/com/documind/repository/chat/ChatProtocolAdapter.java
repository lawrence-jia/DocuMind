package com.documind.repository.chat;

import com.documind.repository.embedding.config.AiModelProperties;

public interface ChatProtocolAdapter {
    String protocol();
    ChatClient.Call newCall(ChatRequest request, AiModelProperties.ChatModelCandidate model);
}
