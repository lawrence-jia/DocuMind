package com.documind.rag.prompt;

import com.documind.repository.chat.ChatMessage;
import java.util.List;

public record RagPreparedPrompt(List<ChatMessage> messages, List<RagCitation> citations) {
    public RagPreparedPrompt { messages = List.copyOf(messages); citations = List.copyOf(citations); }
}
