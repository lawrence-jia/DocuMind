package com.documind.rag.service;

import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.prompt.RagCitation;
import com.documind.repository.chat.ChatMessage;

import java.util.List;
import java.util.function.Consumer;

/** The chat task owns admission, cancellation, history, SSE and persistence in both modes. */
public interface AgentChat {
    record Turn(String taskId, String conversationId, String userId, String question, List<String> kbIds,
                String summary, List<ChatMessage> history, ChatAttachmentService.Context attachments, long deadline) {
        public Turn {
            kbIds = kbIds.stream().distinct().toList();
            history = List.copyOf(history);
        }
    }

    record Reply(String answer, List<RagCitation> sources, String snapshotId,
                 List<String> runs, List<String> tools) {}

    interface Call {
        Reply execute(Consumer<String> progress);
        void cancel();
    }

    Call open(Turn turn);
}
