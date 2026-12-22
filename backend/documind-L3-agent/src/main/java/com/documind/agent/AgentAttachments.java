package com.documind.agent;

import com.documind.rag.attachment.AttachmentEvidence;
import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.service.AgentChat.Turn;
import com.documind.repository.chat.ChatClient;
import com.documind.repository.rerank.ResourceLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.concurrent.atomic.AtomicReference;

/** Convert images at the DocuMind boundary. Only text, never object references or image URLs, reaches Keel. */
record AgentAttachments(ChatAttachmentService attachments, ChatClient client, ResourceLimiter limits, ObjectMapper json) {
    Turn prepare(Turn turn, AtomicReference<ChatClient.Call> active, Runnable check) {
        var context = turn.attachments();
        if (!context.present()) return turn;
        var prepared = new AttachmentEvidence(attachments, client, limits, json).prepare(context, active, check);
        return new Turn(turn.taskId(), turn.conversationId(), turn.userId(), turn.question(), turn.kbIds(),
                prepared, turn.deadline());
    }
}
