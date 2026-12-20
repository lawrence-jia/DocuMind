package com.documind.rag;

import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.rag.retrieval.RetrievalPipeline;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.rerank.*;
import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.controller.dto.RagChatRequest;
import com.documind.rag.history.RagHistoryStore;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.service.AgentChat;
import com.documind.rag.service.ChatTaskService;
import com.documind.rag.service.ConversationSummaryDispatcher;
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
import java.util.Optional;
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
        var service = chat(tasks, retrieval, prompts, history, terms, rewrite, client, models, properties, scheduler,
                attachments, traceMapper, mock(JevDecisionClient.class), mock(ConversationSummaryDispatcher.class), null);
        return new Harness(service, tasks, retrieval, history, terms, rewrite, attachments, client, traceMapper, properties, scheduler);
    }

    private RagChatService chat(ChatTaskService tasks, RagRetrievalService retrieval, RagPromptBuilder prompts,
                                RagHistoryStore history, QueryTermNormalizer terms, QueryRewriteService rewrite,
                                ChatClient client, AiModelProperties models, RagChatProperties properties,
                                java.util.concurrent.ScheduledExecutorService scheduler, ChatAttachmentService attachments,
                                RagTraceMapper traceMapper, JevDecisionClient judge, ConversationSummaryDispatcher summaries, AgentChat agent) {
        var limits = new ResourceLimiter(4,4,4,4,8,1500,false);
        var pipeline = new RetrievalPipeline(retrieval, terms, rewrite, prompts, judge, limits, client, models, properties);
        return new RagChatService(tasks, pipeline, prompts, history, client, models, properties, Runnable::run, Runnable::run,
                scheduler, attachments, new RagTraceRecorder(traceMapper, new ObjectMapper(), TestIds.create()),
                summaries, limits, Optional.empty(), Optional.ofNullable(agent));
    }

    private RagChatService withRetrieval(Harness h, KnowledgeBaseCatalog catalog, KnowledgeVectorSearchService search,
                                          EmbeddingService embeddings, JevDecisionClient jev) {
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("test-model");
        var service = new RagRetrievalService(catalog, embeddings, search, h.properties(), mock(ConfiguredReranker.class),
                java.util.Optional.of(jev), null, java.util.Optional.empty());
        return chat(h.tasks(), service, new RagPromptBuilder(h.properties(), new ObjectMapper()), h.history(), h.terms(),
                h.rewrite(), h.client(), models, h.properties(), h.scheduler(), h.attachments(), h.traceMapper(), jev,
                mock(ConversationSummaryDispatcher.class), null);
    }

    @Test void agentSkipsBothLocalHistoryAndSummaryDispatches() {
        var request = new RagChatRequest("查手册", List.of("kb"), null, "k", List.of(), null, RagChatRequest.Mode.AGENT);
        try (var h = newHarness(request, "", List.of())) {
            var summaries = mock(ConversationSummaryDispatcher.class);
            var agent = mock(AgentChat.class);
            var call = mock(AgentChat.Call.class);
            when(agent.open(any())).thenReturn(call);
            when(call.execute(any())).thenReturn(new AgentChat.Reply("answer", List.of(), "snapshot", "run", List.of(), null));
            var service = chat(h.tasks(), h.retrieval(), new RagPromptBuilder(h.properties(), new ObjectMapper()),
                    h.history(), h.terms(), h.rewrite(), h.client(), new AiModelProperties(), h.properties(),
                    h.scheduler(), h.attachments(), h.traceMapper(), mock(JevDecisionClient.class), summaries, agent);
            service.start("user1", request);
            verify(h.tasks()).complete("user1", "task", "answer", List.of());
            verifyNoInteractions(h.history(), summaries, h.retrieval(), h.rewrite(), h.client());
        }
    }

    @Test void disabledAgentCannotFallThroughOrCreateAnEmptyConversation() {
        var request = new RagChatRequest("查手册", List.of("kb"), null, "k", List.of(), null, RagChatRequest.Mode.AGENT);
        try (var h = newHarness(request, "", List.of())) {
            org.junit.jupiter.api.Assertions.assertThrows(com.documind.foundation.exceptions.ClientException.class,
                    () -> h.service().start("user1", request));
            verify(h.tasks(), never()).begin(anyString(), any());
            verifyNoInteractions(h.retrieval(), h.client());
        }
    }

    @Test
    void unifiedChatUsesJevThenAnswersWithCitations() {
        var req = new RagChatRequest("Redis 的持久化方式？", List.of("kb1"), "conv", "adaptive");
        try (var h = newHarness(req, "", List.of())) {
            var catalog = mock(KnowledgeBaseCatalog.class);
            var search = mock(KnowledgeVectorSearchService.class);
            var embeddings = mock(EmbeddingService.class);
            var properties = new JevProperties();
            properties.setEnabled(true);
            properties.setUrl("http://localhost/jev");
            var responses = new java.util.ArrayDeque<>(List.of(
                    "{\"decision\":{\"noul\":0.10}}",
                    "{\"candidate_0\":{\"noul\":0.85},\"candidate_1\":{\"noul\":0.98}}",
                    "{\"decision\":{\"noul\":0.99}}"));
            var http = new okhttp3.OkHttpClient.Builder().addInterceptor(chain ->
                    new okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                            .code(200).message("OK").body(okhttp3.ResponseBody.create(
                                    "{\"answers\":" + responses.remove() + "}", okhttp3.MediaType.get("application/json")))
                            .build()).build();
            var limits = new ResourceLimiter(3, 2, 2, 2, 2, 100, false);
            var rdb = new KnowledgeVectorSearchService.Hit("1","doc","kb1","RDB 快照",.1,"Redis","txt");
            var aof = new KnowledgeVectorSearchService.Hit("2","doc","kb1","AOF 日志",.2,"Redis","txt");
            when(catalog.requireReady("kb1")).thenReturn(new KnowledgeBaseCatalog.Scope("kb1","Redis","col","model"));
            when(embeddings.embed(req.question(), "model")).thenReturn(List.of(1f,0f));
            when(search.search(eq("col"),any(),anyInt(),any())).thenReturn(List.of(rdb));
            when(search.searchKeywords(eq("col"),anyString(),eq(10),any())).thenReturn(List.of(rdb));
            when(search.searchKeywords(eq("col"),anyString(),eq(30),any())).thenReturn(List.of(rdb,aof));
            when(search.retainCurrent(anyString(),anyList(),any())).thenAnswer(c -> c.getArgument(1));
            when(search.expand(anyString(),anyList(),any())).thenAnswer(c -> c.getArgument(1));
            var jev = new JevDecisionClient(properties, new ObjectMapper(), http, limits);
            when(h.tasks().complete(anyString(),anyString(),anyString(),anyList())).thenReturn(true);
            withRetrieval(h, catalog, search, embeddings, jev).start("user1", req);
            verify(embeddings).embed(req.question(),"model");
            org.junit.jupiter.api.Assertions.assertTrue(responses.isEmpty());
            verify(h.tasks()).complete(eq("user1"),eq("task"),eq("model-reply"),
                    argThat(c -> c.size() == 2 && c.get(0).snippet().contains("AOF")));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void adaptiveFallbackGeneratesWithoutInventingSources(boolean partial) {
        var req = new RagChatRequest("什么是快照？", List.of("kb1"), "conv", "adaptive-fallback");
        try (var h = newHarness(req, "", List.of())) {
            var limits = new ResourceLimiter(2, 2, 2, 2, 2, 100, false);
            var catalog = mock(KnowledgeBaseCatalog.class);
            var search = mock(KnowledgeVectorSearchService.class);
            var jev = mock(JevDecisionClient.class);
            when(jev.isEnabled()).thenReturn(true);
            when(catalog.requireReady("kb1")).thenReturn(new KnowledgeBaseCatalog.Scope("kb1","Redis","col",null,false,true));
            var hit = new KnowledgeVectorSearchService.Hit("1","doc","kb1","RDB 快照",.1,"Redis","txt");
            when(search.searchKeywords(eq("col"),anyString(),anyInt(),any()))
                    .thenReturn(partial ? List.of(hit) : List.of());
            when(search.retainCurrent(anyString(),anyList(),any())).thenAnswer(c -> c.getArgument(1));
            when(search.expand(anyString(),anyList(),any())).thenAnswer(c -> c.getArgument(1));
            h.properties().setGroundingMode(RagChatProperties.GroundingMode.HYBRID_LABELED);
            when(h.tasks().complete(anyString(),anyString(),anyString(),anyList())).thenReturn(true);
            withRetrieval(h, catalog, search, null, jev).start("user1", req);
            verify(h.client()).newCall(argThat(call -> call.messages().get(0).content()
                    .contains(partial ? "模型补充" : "通用知识")));
            verify(h.tasks()).complete(eq("user1"),eq("task"),eq("model-reply"),
                    argThat(sources -> sources.size() == (partial ? 1 : 0)));
        }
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
            when(h.retrieval().retrieveRouted(anyList(), any(), anyList(), isNull(), any(), any())).thenReturn(List.of());
            h.service().start("user1", reqNoHistory);

            verify(h.retrieval()).retrieveRouted(anyList(), any(), anyList(), isNull(), any(), any());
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
            when(h.retrieval().retrieveRouted(anyList(), any(), anyList(), isNull(), any(), any())).thenReturn(List.of());
            h.service().start("user1", reqNoAtt);

            verify(h.retrieval()).retrieveRouted(anyList(), any(), anyList(), isNull(), any(), any());
        }
    }

    @Test
    void disablingIntentRoutingForcesRetrievalEvenForChitchat() {
        var req = new RagChatRequest("你好", List.of("kb1"), "conv", "req-disabled");
        try (var h = newHarness(req, "", List.of())) {
            h.properties().setIntentRoutingEnabled(false);
            when(h.rewrite().understand(eq("你好"), anyList(), eq(false), eq("test-model"), any()))
                    .thenReturn(new QueryRewriteService.RewriteResult(QueryRewriteService.QueryIntent.CHITCHAT, List.of("你好")));
            when(h.retrieval().retrieveRouted(anyList(), any(), anyList(), isNull(), any(), any())).thenReturn(List.of());
            h.service().start("user1", req);

            verify(h.retrieval()).retrieveRouted(anyList(), any(), anyList(), isNull(), any(), any());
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
            when(h.retrieval().retrieveRouted(anyList(), any(), anyList(), isNull(), any(), any())).thenReturn(List.of());
            h.service().start("user1", reqFixed);

            verifyNoInteractions(h.client());
            verify(h.tasks()).complete("user1", "task", "自定义无依据提示", List.of());
        }

        var reqModel = new RagChatRequest("冷门问题", List.of("kb1"), "conv", "req-model");
        try (var h = newHarness(reqModel, "", List.of())) {
            h.properties().setFallbackStrategy(RagChatProperties.FallbackStrategy.MODEL);
            when(h.rewrite().understand(eq("冷门问题"), anyList(), eq(false), eq("test-model"), any()))
                    .thenReturn(new QueryRewriteService.RewriteResult(QueryRewriteService.QueryIntent.KB_SEARCH, List.of("冷门问题")));
            when(h.retrieval().retrieveRouted(anyList(), any(), anyList(), isNull(), any(), any())).thenReturn(List.of());
            h.service().start("user1", reqModel);

            verify(h.client()).newCall(argThat((ChatRequest call) ->
                    call.messages().get(0).content().contains("当前知识库未检索到与用户问题直接相关的证据")));
            verify(h.tasks()).complete("user1", "task", "model-reply", List.of());
        }
    }
}
