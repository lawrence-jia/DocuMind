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

    /** Intake includes the first retrieval. No question, draft or source text enters these timings. */
    record DecisionTiming(String stage, int step, String verdict, String fallback, long elapsedMs) {}

    record Reply(String answer, List<RagCitation> sources, String snapshotId,
                 String runId, List<String> tools, JevDecision jev, List<DecisionTiming> decisions, EvidenceState evidenceState) {
        public Reply(String answer, List<RagCitation> sources, String snapshotId,
                     String runId, List<String> tools, JevDecision jev) {
            this(answer, sources, snapshotId, runId, tools, jev, List.of(), EvidenceState.UNVERIFIED);
        }
    }

    interface Call {
        Reply execute(Consumer<String> progress);
        void cancel();
    }

    Call open(Turn turn);
}
