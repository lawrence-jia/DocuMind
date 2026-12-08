package com.documind.rag;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.documind.rag.config.RagChatProperties;
import com.documind.rag.history.RagHistoryStore;
import com.documind.rag.service.AsyncConversationSummaryDispatcher;
import com.documind.repository.chat.ChatClient;
import com.documind.repository.chat.ChatRequest;
import com.documind.repository.embedding.config.AiModelProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

class AsyncConversationSummaryDispatcherTest {

    private static AiModelProperties models() {
        var props = new AiModelProperties();
        props.getChat().setDefaultModel("test-model");
        return props;
    }

    private static RagHistoryStore.History overThresholdHistory() {
        var turns =
                List.of(
                        new RagHistoryStore.Turn("t1", "q1", "a1"),
                        new RagHistoryStore.Turn("t2", "q2", "a2"));
        var older =
                List.of(
                        new RagHistoryStore.Turn("t0", "older question", "older answer"));
        return new RagHistoryStore.History(turns, null, older, false);
    }

    @Test
    void dispatchRunsNonBlockingAndDeduplicatesPerConversation() throws Exception {
        RagHistoryStore history = mock(RagHistoryStore.class);
        ChatClient client = mock(ChatClient.class);
        var properties = new RagChatProperties();
        properties.setSummaryEnabled(true);
        properties.setSummaryStartTurns(2);

        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var saved = new CountDownLatch(1);

        when(client.newCall(any(ChatRequest.class)))
                .thenReturn(
                        new ChatClient.Call() {
                            @Override
                            public void execute(ChatClient.DeltaListener listener) {
                                started.countDown();
                                try {
                                    release.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                listener.onDelta("压缩后的摘要");
                            }

                            @Override
                            public void cancel() {}
                        });
        when(history.saveSummary(eq("u1"), eq("conv-1"), eq("t3"), eq(0L), eq("t0"), eq("压缩后的摘要")))
                .thenAnswer(
                        inv -> {
                            saved.countDown();
                            return true;
                        });

        var pool = Executors.newFixedThreadPool(2);
        ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
        try {
            var dispatcher =
                    new AsyncConversationSummaryDispatcher(
                            history, client, models(), properties, new ObjectMapper(), pool, deadlines);

            // First dispatch returns immediately without waiting for release latch
            assertTrue(dispatcher.dispatch("u1", "conv-1", "t3", overThresholdHistory()));
            assertTrue(started.await(2, TimeUnit.SECONDS));

            // Second concurrent dispatch for the same conversation is deduplicated
            assertFalse(dispatcher.dispatch("u1", "conv-1", "t4", overThresholdHistory()));

            release.countDown();
            assertTrue(saved.await(2, TimeUnit.SECONDS));
            verify(client, times(1)).newCall(any(ChatRequest.class));
            verify(history).saveSummary("u1", "conv-1", "t3", 0L, "t0", "压缩后的摘要");
        } finally {
            pool.shutdownNow();
            deadlines.shutdownNow();
        }
    }

    @Test
    void rejectedExecutionCleansInFlightStateAndReturnsFalse() {
        RagHistoryStore history = mock(RagHistoryStore.class);
        ChatClient client = mock(ChatClient.class);
        var properties = new RagChatProperties();
        properties.setSummaryEnabled(true);
        properties.setSummaryStartTurns(2);

        Executor rejecting =
                cmd -> {
                    throw new RejectedExecutionException("full");
                };
        ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
        try {
            var dispatcher =
                    new AsyncConversationSummaryDispatcher(
                            history, client, models(), properties, new ObjectMapper(), rejecting, deadlines);

            assertFalse(dispatcher.dispatch("u1", "conv-1", "t3", overThresholdHistory()));
            assertFalse(dispatcher.dispatchPostTurn("u1", "conv-1", "t3"));
            verifyNoInteractions(client);
        } finally {
            deadlines.shutdownNow();
        }
    }

    @Test
    void dispatchPostTurnLoadsHistoryAndPersistsSummary() throws Exception {
        RagHistoryStore history = mock(RagHistoryStore.class);
        ChatClient client = mock(ChatClient.class);
        var properties = new RagChatProperties();
        properties.setSummaryEnabled(true);
        properties.setSummaryStartTurns(2);

        when(history.loadForSummary("u1", "conv-2", "t3", properties.getHistoryKeepTurns()))
                .thenReturn(overThresholdHistory());
        when(client.newCall(any(ChatRequest.class)))
                .thenReturn(
                        new ChatClient.Call() {
                            @Override
                            public void execute(ChatClient.DeltaListener listener) {
                                listener.onDelta("后置摘要");
                            }

                            @Override
                            public void cancel() {}
                        });
        var saved = new CountDownLatch(1);
        when(history.saveSummary("u1", "conv-2", "t3", 0L, "t0", "后置摘要"))
                .thenAnswer(
                        inv -> {
                            saved.countDown();
                            return true;
                        });

        var pool = Executors.newSingleThreadExecutor();
        ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
        try {
            var dispatcher =
                    new AsyncConversationSummaryDispatcher(
                            history, client, models(), properties, new ObjectMapper(), pool, deadlines);

            assertTrue(dispatcher.dispatchPostTurn("u1", "conv-2", "t3"));
            assertTrue(saved.await(2, TimeUnit.SECONDS));
            verify(history).saveSummary("u1", "conv-2", "t3", 0L, "t0", "后置摘要");
        } finally {
            pool.shutdownNow();
            deadlines.shutdownNow();
        }
    }
}
