package com.documind.rag;

import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.foundation.exceptions.ClientException;
import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.controller.dto.RagChatRequest;
import com.documind.rag.history.RagHistoryStore;
import com.documind.rag.dao.mapper.ChatMessageMapper;
import com.documind.rag.dao.mapper.ChatTaskMapper;
import com.documind.rag.dao.mapper.ConversationMapper;
import com.documind.rag.dao.entity.ChatTaskDO;
import com.documind.rag.dao.entity.ConversationDO;
import com.documind.rag.dao.entity.ChatMessageDO;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.service.ChatTaskService;
import com.documind.rag.service.ConversationSummaryDispatcher;
import com.documind.rag.service.QueryRewriteService;
import com.documind.rag.service.QueryTermNormalizer;
import com.documind.rag.service.RagChatService;
import com.documind.rag.stream.RagEvents;
import com.documind.rag.trace.RagTraceMapper;
import com.documind.rag.trace.RagTraceRecorder;
import com.documind.repository.chat.ChatClient;
import com.documind.repository.embedding.config.AiModelProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RagChatResumeTest {

    private static List<String> attachCapturingHandler(SseEmitter emitter) throws Exception {
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        Class<?> handlerType = Class.forName(ResponseBodyEmitter.class.getName() + "$Handler");
        Object proxy = Proxy.newProxyInstance(
                handlerType.getClassLoader(),
                new Class<?>[]{handlerType},
                (p, method, args) -> {
                    String name = method.getName();
                    if ("send".equals(name)) {
                        if (args.length == 2 && args[0] != null) {
                            events.add(args[0].toString());
                        } else if (args.length == 1 && args[0] instanceof Set<?> items) {
                            StringBuilder sb = new StringBuilder();
                            for (Object item : items) {
                                if (item instanceof ResponseBodyEmitter.DataWithMediaType dm && dm.getData() != null) {
                                    sb.append(dm.getData());
                                }
                            }
                            events.add(sb.toString());
                        }
                    } else if ("complete".equals(name)) {
                        events.add("[COMPLETE]");
                    } else if ("completeWithError".equals(name)) {
                        events.add("[ERROR]");
                    }
                    return null;
                });
        Method init = ResponseBodyEmitter.class.getDeclaredMethod("initialize", handlerType);
        init.setAccessible(true);
        init.invoke(emitter, proxy);
        return events;
    }

    private static void attachFailingHandler(SseEmitter emitter) throws Exception {
        Class<?> handlerType = Class.forName(ResponseBodyEmitter.class.getName() + "$Handler");
        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
        Object proxy = Proxy.newProxyInstance(
                handlerType.getClassLoader(),
                new Class<?>[]{handlerType},
                (p, method, args) -> {
                    if ("send".equals(method.getName()) && armed.get()) {
                        throw new IOException("broken pipe");
                    }
                    return null;
                });
        Method init = ResponseBodyEmitter.class.getDeclaredMethod("initialize", handlerType);
        init.setAccessible(true);
        init.invoke(emitter, proxy);
        armed.set(true);
    }

    private static String extractEarlyData(SseEmitter emitter) throws Exception {
        Field f = ResponseBodyEmitter.class.getDeclaredField("earlySendAttempts");
        f.setAccessible(true);
        Object attempts = f.get(emitter);
        if (attempts instanceof Set<?> set) {
            StringBuilder sb = new StringBuilder();
            for (Object item : set) {
                if (item instanceof ResponseBodyEmitter.DataWithMediaType dm && dm.getData() != null) {
                    sb.append(dm.getData());
                }
            }
            return sb.toString();
        }
        return "";
    }

    private RagChatService newService(
            ChatTaskService tasks,
            ChatClient client,
            RagChatProperties properties,
            Executor chatExecutor,
            Executor sseExecutor,
            ScheduledExecutorService deadlines) {
        var json = new ObjectMapper();
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("test-model");
        var history = mock(RagHistoryStore.class);
        when(history.load(anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(new RagHistoryStore.History(List.of(), null, List.of(), false));
        var attachments = mock(ChatAttachmentService.class);
        when(attachments.context(anyString(), anyString(), anyString()))
                .thenReturn(new ChatAttachmentService.Context("", List.of()));
        when(attachments.withImages(anyList(), any())).thenAnswer(c -> c.getArgument(0));
        return new RagChatService(
                tasks,
                mock(com.documind.rag.retrieval.RetrievalPipeline.class),
                new RagPromptBuilder(properties, json),
                history,
                client,
                models,
                properties,
                chatExecutor,
                sseExecutor,
                deadlines,
                attachments,
                new RagTraceRecorder(mock(RagTraceMapper.class), json, TestIds.create()),
                mock(ConversationSummaryDispatcher.class),
                new com.documind.repository.rerank.ResourceLimiter(4,4,4,4,8,1500,false), java.util.Optional.empty(), java.util.Optional.empty());
    }

    @Test
    void disconnectKeepsBackgroundGenerationAndPersistsFinalAnswer() throws Exception {
        var properties = new RagChatProperties();
        properties.setDisconnectGraceSeconds(60);
        var tasks = mock(ChatTaskService.class);
        var request = new RagChatRequest("Hello", List.of(), "conv1", "req1", List.of(), true);
        when(tasks.begin("user1", request))
                .thenReturn(new ChatTaskService.Registration("conv1", "task1", "q1", "a1", "RUNNING", true));
        when(tasks.state("user1", "task1"))
                .thenReturn(new ChatTaskService.State("conv1", "task1", "a1", "RUNNING", System.currentTimeMillis() + 30_000));
        when(tasks.complete(eq("user1"), eq("task1"), eq("part1-part2"), eq(List.of()))).thenReturn(true);

        CountDownLatch firstSent = new CountDownLatch(1);
        CountDownLatch allowSecond = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        ChatClient client = mock(ChatClient.class);
        when(client.newCall(any())).thenReturn(new ChatClient.Call() {
            @Override
            public void execute(ChatClient.DeltaListener listener) {
                listener.onDelta("part1-");
                firstSent.countDown();
                try {
                    assertTrue(allowSecond.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                listener.onDelta("part2");
                finished.countDown();
            }

            @Override
            public void cancel() {}
        });

        var chatPool = Executors.newSingleThreadExecutor();
        var ssePool = Executors.newSingleThreadExecutor();
        var deadlines = Executors.newSingleThreadScheduledExecutor();
        try {
            var svc = newService(tasks, client, properties, chatPool, ssePool, deadlines);
            var start = svc.start("user1", request);
            assertTrue(firstSent.await(5, TimeUnit.SECONDS));
            attachFailingHandler(start.emitter());
            allowSecond.countDown();
            assertTrue(finished.await(5, TimeUnit.SECONDS));
            verify(tasks, timeout(5000)).complete("user1", "task1", "part1-part2", List.of());
            verify(tasks, never()).fail(anyString(), anyString(), any(), any(), eq(ChatTaskService.Failure.DISCONNECTED));
        } finally {
            chatPool.shutdownNow();
            ssePool.shutdownNow();
            deadlines.shutdownNow();
        }
    }

    @Test
    void resumeMidStreamSendsSnapshotBeforeSubsequentDeltas() throws Exception {
        var properties = new RagChatProperties();
        properties.setDisconnectGraceSeconds(60);
        var tasks = mock(ChatTaskService.class);
        var request = new RagChatRequest("Hello", List.of(), "conv1", "req2", List.of(), true);
        when(tasks.begin("user1", request))
                .thenReturn(new ChatTaskService.Registration("conv1", "task2", "q2", "a2", "RUNNING", true));
        when(tasks.state("user1", "task2"))
                .thenReturn(new ChatTaskService.State("conv1", "task2", "a2", "RUNNING", System.currentTimeMillis() + 30_000));
        when(tasks.snapshot("user1", "task2")).thenReturn(
                new ChatTaskService.SnapshotView("conv1", "task2", "a2", "RUNNING", "", List.of(), null));
        when(tasks.complete(eq("user1"), eq("task2"), eq("AB"), eq(List.of()))).thenReturn(true);

        CountDownLatch firstWritten = new CountDownLatch(1);
        CountDownLatch allowSecond = new CountDownLatch(1);
        ChatClient client = mock(ChatClient.class);
        when(client.newCall(any())).thenReturn(new ChatClient.Call() {
            @Override
            public void execute(ChatClient.DeltaListener listener) {
                listener.onDelta("A");
                firstWritten.countDown();
                try {
                    assertTrue(allowSecond.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                listener.onDelta("B");
            }

            @Override
            public void cancel() {}
        });

        var chatPool = Executors.newSingleThreadExecutor();
        var ssePool = Executors.newSingleThreadExecutor();
        var deadlines = Executors.newSingleThreadScheduledExecutor();
        try {
            var svc = newService(tasks, client, properties, chatPool, ssePool, deadlines);
            var initial = svc.start("user1", request);
            var previous = attachCapturingHandler(initial.emitter());
            assertTrue(firstWritten.await(5, TimeUnit.SECONDS));

            SseEmitter resumed = svc.resume("user1", "task2");
            List<String> events = attachCapturingHandler(resumed);
            ssePool.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertTrue(String.join("|", previous).contains("event:" + RagEvents.REPLACED));
            allowSecond.countDown();
            verify(tasks, timeout(5000)).complete("user1", "task2", "AB", List.of());
            chatPool.submit(() -> {}).get(5, TimeUnit.SECONDS);
            ssePool.submit(() -> {}).get(5, TimeUnit.SECONDS);

            String joined = extractEarlyData(resumed) + "|" + String.join("|", events);
            int metaPos = joined.indexOf("event:" + RagEvents.META);
            int snapPos = joined.indexOf("event:" + RagEvents.SNAPSHOT);
            int msgPos = joined.indexOf("event:" + RagEvents.MESSAGE);
            int finishPos = joined.indexOf("event:" + RagEvents.FINISH);
            assertTrue(metaPos >= 0, "Expected meta event in: " + joined);
            assertTrue(snapPos > metaPos, "Expected snapshot after meta in: " + joined);
            assertTrue(joined.contains("content=A, sequence=1"), "Expected snapshot content A in: " + joined);
            assertTrue(msgPos > snapPos, "Expected delta after snapshot in: " + joined);
            assertTrue(joined.contains("delta=B, sequence=2"), "Expected delta B in: " + joined);
            assertTrue(finishPos > msgPos, "Expected finish after delta in: " + joined);
        } finally {
            chatPool.shutdownNow();
            ssePool.shutdownNow();
            deadlines.shutdownNow();
        }
    }

    @Test
    void resumeAfterCompletionReplaysDatabaseSnapshotAndRejectsWrongUser() throws Exception {
        var properties = new RagChatProperties();
        var tasks = mock(ChatTaskService.class);
        when(tasks.snapshot("user1", "done1"))
                .thenReturn(new ChatTaskService.SnapshotView("conv1", "done1", "m1", "SUCCESS", "final answer", List.of(), null));
        when(tasks.snapshot("other", "done1")).thenThrow(new ClientException("任务不存在或无权访问"));

        var deadlines = Executors.newSingleThreadScheduledExecutor();
        try {
            var svc = newService(tasks, mock(ChatClient.class), properties, Runnable::run, Runnable::run, deadlines);
            assertThrows(ClientException.class, () -> svc.resume("other", "done1"));

            SseEmitter emitter = svc.resume("user1", "done1");
            String joined = extractEarlyData(emitter);
            assertTrue(joined.contains("event:" + RagEvents.SNAPSHOT), "Actual: " + joined);
            assertTrue(joined.contains("content=final answer, sequence=1"), "Actual: " + joined);
            assertTrue(joined.contains("event:" + RagEvents.SOURCES), "Actual: " + joined);
            assertTrue(joined.contains("event:" + RagEvents.FINISH), "Actual: " + joined);
        } finally {
            deadlines.shutdownNow();
        }
    }

    @Test
    void gracePeriodCancelsDisconnectedTaskWhenClientDoesNotReturn() throws Exception {
        var properties = new RagChatProperties();
        properties.setDisconnectGraceSeconds(1);
        var tasks = mock(ChatTaskService.class);
        var request = new RagChatRequest("Hello", List.of(), "conv1", "req3", List.of(), true);
        when(tasks.begin("user1", request))
                .thenReturn(new ChatTaskService.Registration("conv1", "task3", "q3", "a3", "RUNNING", true));
        when(tasks.state("user1", "task3"))
                .thenReturn(new ChatTaskService.State("conv1", "task3", "a3", "RUNNING", System.currentTimeMillis() + 30_000));
        when(tasks.fail(eq("user1"), eq("task3"), any(), any(), eq(ChatTaskService.Failure.DISCONNECTED)))
                .thenReturn(true);

        AtomicBoolean cancelled = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(1);
        ChatClient.DeltaListener[] listenerHolder = new ChatClient.DeltaListener[1];
        ChatClient client = mock(ChatClient.class);
        when(client.newCall(any())).thenReturn(new ChatClient.Call() {
            @Override
            public void execute(ChatClient.DeltaListener listener) {
                listenerHolder[0] = listener;
                started.countDown();
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public void cancel() {
                cancelled.set(true);
            }
        });

        var chatPool = Executors.newSingleThreadExecutor();
        var ssePool = Executors.newSingleThreadExecutor();
        var deadlines = Executors.newSingleThreadScheduledExecutor();
        try {
            var svc = newService(tasks, client, properties, chatPool, ssePool, deadlines);
            var start = svc.start("user1", request);
            assertTrue(started.await(5, TimeUnit.SECONDS));

            // Trigger disconnect by failing the initial emitter's send handler on next send.
            attachFailingHandler(start.emitter());
            listenerHolder[0].onDelta("x");
            verify(tasks, timeout(4000)).fail(eq("user1"), eq("task3"), any(), any(), eq(ChatTaskService.Failure.DISCONNECTED));
            assertTrue(cancelled.get());
        } finally {
            chatPool.shutdownNow();
            ssePool.shutdownNow();
            deadlines.shutdownNow();
        }
    }

    @Test
    void resumeChecksConversationAndAssistantOwnershipBeforeReplaying() {
        var conversations = mock(ConversationMapper.class);
        var messages = mock(ChatMessageMapper.class);
        var tasks = mock(ChatTaskMapper.class);
        var service = new ChatTaskService(conversations, messages, tasks, mock(KnowledgeBaseCatalog.class),
                new RagChatProperties(), new ObjectMapper(), mock(jakarta.validation.Validator.class),
                mock(org.springframework.transaction.PlatformTransactionManager.class), mock(ChatAttachmentService.class), TestIds.create());
        var task = new ChatTaskDO();
        task.setConversationId("c");
        task.setAssistantMessageId("a");
        when(tasks.findOwned("u", "t")).thenReturn(task);
        assertThrows(ClientException.class, () -> service.snapshot("u", "t"));
        verifyNoInteractions(messages);
        when(conversations.findOwned("u", "c")).thenReturn(new ConversationDO());
        var message = new ChatMessageDO();
        message.setConversationId("c");
        message.setRole("assistant");
        message.setUserId("other");
        when(messages.selectById("a")).thenReturn(message);
        assertThrows(ClientException.class, () -> service.snapshot("u", "t"));
        message.setUserId("u");
        message.setContent("full answer");
        assertEquals("full answer", service.snapshot("u", "t").content());
    }

    @Test
    void returningWithinGraceKeepsTaskAliveUntilExplicitStop() throws Exception {
        var properties = new RagChatProperties();
        properties.setDisconnectGraceSeconds(1);
        var tasks = mock(ChatTaskService.class);
        var request = new RagChatRequest("Hello", List.of(), "c", "return", List.of(), true);
        when(tasks.begin("u", request)).thenReturn(new ChatTaskService.Registration("c","t","q","a","RUNNING",true));
        when(tasks.state("u", "t")).thenReturn(new ChatTaskService.State("c","t","a","RUNNING",System.currentTimeMillis()+30000));
        when(tasks.snapshot("u", "t")).thenReturn(new ChatTaskService.SnapshotView("c","t","a","RUNNING","",List.of(),null));
        when(tasks.cancel("u", "t", "A", List.of())).thenReturn(true);
        var listener = new CompletableFuture<ChatClient.DeltaListener>();
        var stopped = new CountDownLatch(1);
        var client = mock(ChatClient.class);
        when(client.newCall(any())).thenReturn(new ChatClient.Call() {
            public void execute(ChatClient.DeltaListener sink) {
                listener.complete(sink);
                try { stopped.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            public void cancel() { stopped.countDown(); }
        });
        var pool = Executors.newSingleThreadExecutor();
        var deadlines = Executors.newSingleThreadScheduledExecutor();
        try {
            var svc = newService(tasks, client, properties, pool, Runnable::run, deadlines);
            var initial = svc.start("u", request);
            var sink = listener.get(5, TimeUnit.SECONDS);
            attachFailingHandler(initial.emitter());
            sink.onDelta("A");
            var resumed = svc.resume("u", "t");
            assertTrue(extractEarlyData(resumed).contains("content=A"));
            var events = attachCapturingHandler(resumed);
            assertFalse(stopped.await(1200, TimeUnit.MILLISECONDS));
            svc.stop("u", "t");
            assertTrue(stopped.await(1, TimeUnit.SECONDS));
            pool.submit(() -> {}).get(5, TimeUnit.SECONDS);
            verify(tasks).cancel("u", "t", "A", List.of());
            verify(tasks, never()).fail(anyString(), anyString(), any(), any(), any());
            assertTrue(String.join("|", events).contains("event:cancel"));
        } finally {
            stopped.countDown();
            pool.shutdownNow();
            deadlines.shutdownNow();
        }
    }
}
