package com.documind.rag.service;

import com.documind.rag.history.RagHistoryStore;

/**
 * Dispatches multi-turn conversation summarization asynchronously so the main RAG chat pipeline
 * does not block TTFT waiting for summary generation.
 */
public interface ConversationSummaryDispatcher {

    /**
     * Schedules an asynchronous summary refresh for {@code context} if thresholds are met and no
     * summary task is currently in-flight for {@code conversationId}.
     */
    boolean dispatch(String userId, String conversationId, String taskId, RagHistoryStore.History context);

    /**
     * Loads the latest conversation history in the background after a successful turn and schedules
     * summarization if thresholds are met.
     */
    boolean dispatchPostTurn(String userId, String conversationId, String taskId);
}
