package com.documind.rag;

import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.controller.dto.RagChatRequest;
import com.documind.rag.history.RagHistoryStore;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.service.ChatTaskService;
import com.documind.rag.service.QueryRewriteService;
import com.documind.rag.service.QueryTermNormalizer;
import com.documind.rag.service.RagChatService;
import com.documind.rag.trace.RagTraceMapper;
import com.documind.rag.trace.RagTraceRecorder;
import com.documind.repository.chat.ChatClient;
import com.documind.repository.chat.ChatRequest;
import com.documind.repository.embedding.config.AiModelProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Executors;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RagIntentRoutingAndFallbackTest {

    private record Harness(
            RagChatService service,
            ChatTaskService tasks,
            RagRetrievalService retrieval,
            RagHistoryStore history,
            QueryTermNormalizer terms,
            QueryRewriteService rewrite,
            ChatAttachmentService attachments,
            ChatClient client,
            RagTraceMapper traceMapper,
            RagChatProperties properties,
            java.util.concurrent.ScheduledExecutorService scheduler) implements AutoCloseable {
        @Override
        public void close() {
            scheduler.shutdownNow();
        }
    }

    private Harness newHarness(RagChatRequest request, String attachmentText, List<RagHistoryStore.Turn> turns) {
        var json = new ObjectMapper();
        var tasks = mock(ChatTaskService.class);
        var retrieval = mock(RagRetrievalService.class);
        var history = mock(RagHistoryStore.class);
        var terms = mock(QueryTermNormalizer.class);
        var rewrite = mock(QueryRewriteService.class);
        var attachments = mock(ChatAttachmentService.class);
        var client = mock(ChatClient.class);
        var traceMapper = mock(RagTraceMapper.class);
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("test-model");
        var properties = new RagChatProperties();
        var prompts = new RagPromptBuilder(properties, json);

        when(tasks.begin("user1", request)).thenReturn(new ChatTaskService.Registration(
                "conv", "task", "qmsg", "amsg", "RUNNING", true));
        when(tasks.state("user1", "task")).thenReturn(new ChatTaskService.State(
                "conv", "task", "amsg", "RUNNING", System.currentTimeMillis() + 30_000));
        when(tasks.complete(eq("user1"), eq("task"), anyString(), eq(List.of()))).thenReturn(true);
        when(attachments.context("user1", "conv", "qmsg")).thenReturn(
                new ChatAttachmentService.Context(attachmentText, List.of()));
        when(attachments.withImages(anyList(), any())).thenAnswer(call -> call.getArgument(0));
        when(history.load(eq("user1"), eq("conv"), eq("task"), anyInt())).thenReturn(
                new RagHistoryStore.History(turns, null, List.of(), false));
        when(terms.normalize(anyString())).thenAnswer(call -> call.getArgument(0));
        when(client.newCall(any())).thenReturn(new ChatClient.Call() {
            @Override
            public void execute(ChatClient.DeltaListener listener) {
                listener.onDelta("model-reply");
            }

            @Override
            public void cancel() {
            }
        });

        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var service = new RagChatService(tasks, retrieval, prompts, history, terms, rewrite,
                json, client, models, properties, Runnable::run, scheduler, attachments,
                new RagTraceRecorder(traceMapper, json));
        return new Harness(service, tasks, retrieval, history, terms, rewrite, attachments, client, traceMapper, properties, scheduler);
    }

    @Test
    void chitchatIntentSkipsRetrievalAndRecordsTrace() {
        var req = new RagChatRequest("你好", List.of("kb1"), "conv", "req-chitchat");
        try (var h = newHarness(req, "", List.of())) {
            when(h.rewrite().understand(eq("你好"), anyList(), eq(false), eq("test-model"), any()))
                    .thenReturn(new QueryRewriteService.RewriteResult(QueryRewriteService.QueryIntent.CHITCHAT, List.of("你好")));
            h.service().start("user1", req);

            verifyNoInteractions(h.retrieval());
            verify(h.client()).newCall(argThat((ChatRequest call) -> "test-model".equals(call.modelId())
                    && call.messages().get(0).content().contains("打招呼或日常对话")));
            verify(h.tasks()).complete("user1", "task", "model-reply", List.of());
            verify(h.traceMapper()).finishNode(anyString(), eq("SUCCESS"), isNull(), any(), anyLong(),
                    argThat(extra -> extra.contains("\"intent\":\"CHITCHAT\"")
                            && extra.contains("\"retrievalSkipped\":true")));
        }
    }

    @Test
    void summarizeIntentSkipsRetrievalWithHistoryAndFallsBackWithoutHistory() {
        var reqWithHistory = new RagChatRequest("总结一下", List.of("kb1"), "conv", "req-sum-1");
        try (var h = newHarness(reqWithHistory, "", List.of(new RagHistoryStore.Turn("t1", "u1", "a1")))) {
            when(h.rewrite().understand(eq("总结一下"), anyList(), eq(false), eq("test-model"), any()))
                    .thenReturn(new QueryRewriteService.RewriteResult(QueryRewriteService.QueryIntent.SUMMARIZE, List.of("总结一下")));
            h.service().start("user1", reqWithHistory);

            verifyNoInteractions(h.retrieval());
            verify(h.client()).newCall(argThat((ChatRequest call) ->
                    call.messages().get(0).content().contains("仅根据已有对话历史和背景摘要")));
            verify(h.tasks()).complete("user1", "task", "model-reply", List.of());
        }

        var reqNoHistory = new RagChatRequest("总结一下", List.of("kb1"), "conv", "req-sum-2");
        try (var h = newHarness(reqNoHistory, "", List.of())) {
            when(h.rewrite().understand(eq("总结一下"), anyList(), eq(false), eq("test-model"), any()))
                    .thenReturn(new QueryRewriteService.RewriteResult(QueryRewriteService.QueryIntent.SUMMARIZE, List.of("总结一下")));
            when(h.retrieval().retrieveRouted(anyList(), any())).thenReturn(List.of());
            h.service().start("user1", reqNoHistory);

            verify(h.retrieval()).retrieveRouted(anyList(), any());
            verifyNoInteractions(h.client());
        }
    }

    @Test
    void attachmentOnlyIntentShortCircuitsWhenPresentAndFallsBackWhenAbsent() {
        var reqWithAtt = new RagChatRequest("总结附件", List.of("kb1"), "conv", "req-att-1", List.of("f1"));
        try (var h = newHarness(reqWithAtt, "附件正文", List.of())) {
            when(h.rewrite().understand(eq("总结附件"), anyList(), eq(true), eq("test-model"), any()))
                    .thenReturn(new QueryRewriteService.RewriteResult(QueryRewriteService.QueryIntent.ATTACHMENT_ONLY, List.of("总结附件")));
            h.service().start("user1", reqWithAtt);

            verifyNoInteractions(h.retrieval());
            verify(h.client()).newCall(argThat((ChatRequest call) -> call.messages().stream()
                    .anyMatch(m -> m.content().contains("附件正文"))));
        }

        var reqNoAtt = new RagChatRequest("总结附件", List.of("kb1"), "conv", "req-att-2");
        try (var h = newHarness(reqNoAtt, "", List.of())) {
            when(h.rewrite().understand(eq("总结附件"), anyList(), eq(false), eq("test-model"), any()))
                    .thenReturn(new QueryRewriteService.RewriteResult(QueryRewriteService.QueryIntent.ATTACHMENT_ONLY, List.of("总结附件")));
            when(h.retrieval().retrieveRouted(anyList(), any())).thenReturn(List.of());
            h.service().start("user1", reqNoAtt);

            verify(h.retrieval()).retrieveRouted(anyList(), any());
        }
    }

    @Test
    void disablingIntentRoutingForcesRetrievalEvenForChitchat() {
        var req = new RagChatRequest("你好", List.of("kb1"), "conv", "req-disabled");
        try (var h = newHarness(req, "", List.of())) {
            h.properties().setIntentRoutingEnabled(false);
            when(h.rewrite().understand(eq("你好"), anyList(), eq(false), eq("test-model"), any()))
                    .thenReturn(new QueryRewriteService.RewriteResult(QueryRewriteService.QueryIntent.CHITCHAT, List.of("你好")));
            when(h.retrieval().retrieveRouted(anyList(), any())).thenReturn(List.of());
            h.service().start("user1", req);

            verify(h.retrieval()).retrieveRouted(anyList(), any());
            verifyNoInteractions(h.client());
        }
    }

    @Test
    void emptyRetrievalRespectsFixedAndModelFallbackStrategies() {
        var reqFixed = new RagChatRequest("冷门问题", List.of("kb1"), "conv", "req-fixed");
        try (var h = newHarness(reqFixed, "", List.of())) {
            h.properties().setFallbackFixedMessage("自定义无依据提示");
            when(h.rewrite().understand(eq("冷门问题"), anyList(), eq(false), eq("test-model"), any()))
                    .thenReturn(new QueryRewriteService.RewriteResult(QueryRewriteService.QueryIntent.KB_SEARCH, List.of("冷门问题")));
            when(h.retrieval().retrieveRouted(anyList(), any())).thenReturn(List.of());
            h.service().start("user1", reqFixed);

            verifyNoInteractions(h.client());
            verify(h.tasks()).complete("user1", "task", "自定义无依据提示", List.of());
        }

        var reqModel = new RagChatRequest("冷门问题", List.of("kb1"), "conv", "req-model");
        try (var h = newHarness(reqModel, "", List.of())) {
            h.properties().setFallbackStrategy(RagChatProperties.FallbackStrategy.MODEL);
            when(h.rewrite().understand(eq("冷门问题"), anyList(), eq(false), eq("test-model"), any()))
                    .thenReturn(new QueryRewriteService.RewriteResult(QueryRewriteService.QueryIntent.KB_SEARCH, List.of("冷门问题")));
            when(h.retrieval().retrieveRouted(anyList(), any())).thenReturn(List.of());
            h.service().start("user1", reqModel);

            verify(h.client()).newCall(argThat((ChatRequest call) ->
                    call.messages().get(0).content().contains("当前知识库未检索到与用户问题直接相关的证据")));
            verify(h.tasks()).complete("user1", "task", "model-reply", List.of());
        }
    }
}
