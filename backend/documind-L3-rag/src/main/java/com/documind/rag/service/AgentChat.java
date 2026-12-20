package com.documind.rag.service;

import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.prompt.RagCitation;

import java.util.List;
import java.util.function.Consumer;

/** The chat task owns admission, cancellation, SSE and the user-visible transcript in both modes. */
public interface AgentChat {
    record Turn(String taskId, String conversationId, String userId, String question, List<String> kbIds,
                ChatAttachmentService.Context attachments, long deadline) {
        public Turn {
            kbIds = kbIds.stream().distinct().toList();
        }
    }

    record JevDecision(String route, int passages, long elapsedMs) {}

    record Reply(String answer, List<RagCitation> sources, String snapshotId,
                 String runId, List<String> tools, JevDecision jev) {}

    interface Call {
        Reply execute(Consumer<String> progress);
        void cancel();
    }

    Call open(Turn turn);
}
