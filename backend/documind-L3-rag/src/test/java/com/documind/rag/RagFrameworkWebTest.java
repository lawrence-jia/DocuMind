package com.documind.rag;

import com.documind.foundation.context.*;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.controller.RagChatController;
import com.documind.rag.controller.dto.RagChatRequest;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.service.*;
import com.documind.rag.stream.RagEvents;
import com.documind.rag.trace.RagTraceMapper;
import com.documind.rag.trace.RagTraceRecorder;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.util.List;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RagFrameworkWebTest {
    final KnowledgeBaseCatalog catalog = mock(KnowledgeBaseCatalog.class);
    final RagChatService chat = mock(RagChatService.class);
    MockMvc mvc;
    @BeforeEach void setup() {
        UserContext.set(LoginUser.builder().userId("user1").role("user").build());
        mvc = MockMvcBuilders.standaloneSetup(new RagChatController(catalog, chat)).build();
        when(chat.start(anyString(), any())).thenAnswer(call -> {
            var emitter = new SseEmitter();
            emitter.complete();
            return new RagChatService.Start(new ChatTaskService.Registration("conv", "task", "question", "answer", "RUNNING", true), emitter);
        });
    }
    @AfterEach void clear() { UserContext.clear(); }
    @Test void ordinaryUserSeesOnlyReadyKbOptionsWithoutInternalConfiguration() throws Exception {
        when(catalog.listReady()).thenReturn(List.of(new KnowledgeBaseCatalog.Scope("kb", "共享库", "private-space", "internal-model")));
        mvc.perform(get("/rag/knowledge-bases")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value("kb"))
                .andExpect(jsonPath("$.data[0].collectionName").doesNotExist())
                .andExpect(jsonPath("$.data[0].embeddingModel").doesNotExist());
    }
    @Test void availableModesAndRequestFingerprintStayBackwardCompatible() throws Exception {
        mvc.perform(get("/rag/v3/modes")).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0]").value("QUICK"));
        when(chat.agentEnabled()).thenReturn(true);
        mvc.perform(get("/rag/v3/modes")).andExpect(jsonPath("$.data[1]").value("AGENT"));

        var json = new ObjectMapper();
        String original = "{\"question\":\"问题\",\"kbIds\":[\"kb\"],\"conversationId\":null,\"requestId\":\"same\"}";
        var quick = json.readValue(original.replace("}", ",\"mode\":\"QUICK\"}"), RagChatRequest.class);
        var smart = json.readValue(original.replace("}", ",\"mode\":\"AGENT\"}"), RagChatRequest.class);
        assertEquals(original, json.writeValueAsString(quick));
        assertNotEquals(original, json.writeValueAsString(smart));
        assertTrue(smart.agent());
    }

    @Test void validChatStartsSseThroughTheOrchestrationBoundary() throws Exception {
        var result = mvc.perform(post("/rag/v3/chat").contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"问题\",\"kbIds\":[\"kb1\",\"kb2\"],\"requestId\":\"request1\"}"))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());
        verify(chat).start(eq("user1"), argThat(request -> request.kbIds().equals(List.of("kb1", "kb2"))));
        verifyNoInteractions(catalog);
    }
    @Test void saturatedNodeReturnsRetryableStatusBeforeOpeningStream() throws Exception {
        when(chat.start(anyString(), any())).thenThrow(new RagChatService.Busy());
        mvc.perform(post("/rag/v3/chat").contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"问题\",\"kbIds\":[\"kb\"],\"requestId\":\"request1\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.code").value("RAG_BUSY"));
    }

    @Test void duplicateRequestReturnsExistingIdsWithoutStartingAnotherStream() throws Exception {
        var existing = new ChatTaskService.Registration("conv", "task", "question", "answer", "SUCCESS", false);
        when(chat.start(anyString(), any())).thenReturn(new RagChatService.Start(existing, null));
        mvc.perform(post("/rag/v3/chat").contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"问题\",\"kbIds\":[\"kb\"],\"requestId\":\"request1\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RAG_REQUEST_EXISTS"))
                .andExpect(jsonPath("$.data.taskId").value("task"));
    }
    @Test void stopUsesLoggedInIdentityAndExistingQueryParameterContract() throws Exception {
        mvc.perform(post("/rag/v3/stop").param("taskId", "task"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("0"));
        verify(chat).stop("user1", "task");
    }
    @Test void resumeUsesLoggedInIdentityAndStartsSseStream() throws Exception {
        when(chat.resume("user1", "task1")).thenAnswer(call -> {
            var emitter = new SseEmitter();
            emitter.complete();
            return emitter;
        });
        var result = mvc.perform(get("/rag/v3/resume").param("taskId", "task1"))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());
        verify(chat).resume("user1", "task1");
    }
    @Test void resumeRejectsInvalidTaskId() throws Exception {
        assertThrows(Exception.class, () -> mvc.perform(get("/rag/v3/resume").param("taskId", " ")));
        verify(chat, never()).resume(anyString(), anyString());
    }
    @Test void invalidOrOversizedScopeIsRejectedBeforeExecution() throws Exception {
        for (String body : List.of("{}", "{\"question\":\"q\",\"kbIds\":[\"a\",\"b\",\"c\",\"d\",\"e\",\"f\",\"g\"],\"requestId\":\"id\"}"))
            mvc.perform(post("/rag/v3/chat").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
        verify(chat, never()).start(anyString(), any());
    }
    @Test void sourceAndDeltaPayloadsMatchDocumentedEventFields() throws Exception {
        var json = new ObjectMapper();
        assertEquals("response", json.readTree(json.writeValueAsString(RagEvents.Delta.response("hello"))).get("type").asText());
        assertEquals("meta", RagEvents.META); assertEquals("sources", RagEvents.SOURCES);
    }
    @Test void httpQuestionLimitUsesUnicodeCodePointsLikeRetrieval() throws Exception {
        var json = new ObjectMapper();
        String body = json.writeValueAsString(java.util.Map.of("question", "😀".repeat(2000), "kbIds", List.of("kb"), "requestId", "id"));
        var result = mvc.perform(post("/rag/v3/chat").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());
        body = json.writeValueAsString(java.util.Map.of("question", "😀".repeat(2001), "kbIds", List.of("kb"), "requestId", "id"));
        mvc.perform(post("/rag/v3/chat").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
    }
    @Test void agentAcceptsUpToEightThousandCodePoints() throws Exception {
        var json = new ObjectMapper();
        var body = new RagChatRequest("😀".repeat(8000), List.of("kb"), null, "id", List.of(), null, RagChatRequest.Mode.AGENT);
        var result = mvc.perform(post("/rag/v3/chat").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());
        var longer = json.writeValueAsString(body).replace(body.question(), body.question() + "x");
        mvc.perform(post("/rag/v3/chat").contentType(MediaType.APPLICATION_JSON).content(longer))
                .andExpect(status().isBadRequest());
    }
    static Stream<RagChatRequest> chatScopes() {
        return Stream.of(
                new RagChatRequest("Explain this", List.of(), "conv", "direct", List.of(), true),
                new RagChatRequest("Explain this", List.of(), "conv", "attachment", List.of("file")),
                new RagChatRequest("Explain this", List.of("kb1"), "conv", "one-kb"),
                new RagChatRequest("Explain this", List.of("kb1", "kb2"), "conv", "two-kbs"),
                new RagChatRequest("Explain this", List.of("kb1"), "conv", "kb-and-file", List.of("file")));
    }

    @ParameterizedTest
    @MethodSource("chatScopes")
    void chatUsesTheExplicitScope(RagChatRequest request) {
        var json = new ObjectMapper();
        var tasks = mock(ChatTaskService.class);
        var retrieval = mock(RagRetrievalService.class);
        var history = mock(com.documind.rag.history.RagHistoryStore.class);
        var terms = mock(QueryTermNormalizer.class);
        var rewrite = mock(QueryRewriteService.class);
        var attachments = mock(ChatAttachmentService.class);
        var client = mock(com.documind.repository.chat.ChatClient.class);
        var traceMapper = mock(RagTraceMapper.class);
        var models = new com.documind.repository.embedding.config.AiModelProperties();
        var properties = new com.documind.rag.config.RagChatProperties();
        var prompts = new com.documind.rag.prompt.RagPromptBuilder(properties, json);
        var attachmentText = request.attachmentIds().isEmpty() ? "" : "Sample attachment contents";
        var expectedTargets = request.kbIds().stream()
                .map(id -> new RagRetrievalService.Target(id, List.of("rephrased question"), 0)).toList();
        var modelAnswer = "Model answer";
        models.getChat().setDefaultModel("test-model");
        when(tasks.begin("user1", request)).thenReturn(new ChatTaskService.Registration(
                "conv", "task", "question", "answer", "RUNNING", true));
        when(tasks.state("user1", "task")).thenReturn(new ChatTaskService.State(
                "conv", "task", "answer", "RUNNING", System.currentTimeMillis() + 30000));
        when(tasks.complete(eq("user1"), eq("task"), anyString(), eq(List.of()))).thenReturn(true);
        when(attachments.context("user1", "conv", "question")).thenReturn(
                new ChatAttachmentService.Context(attachmentText, List.of()));
        when(attachments.withImages(anyList(), any())).thenAnswer(call -> call.getArgument(0));
        when(history.load(eq("user1"), eq("conv"), eq("task"), anyInt())).thenReturn(
                new com.documind.rag.history.RagHistoryStore.History(List.of(), null, List.of(), false));
        when(client.newCall(any())).thenReturn(new com.documind.repository.chat.ChatClient.Call() {
            public void execute(com.documind.repository.chat.ChatClient.DeltaListener listener) {
                listener.onDelta(modelAnswer);
            }
            public void cancel() {}
        });
        when(terms.normalize("Explain this")).thenReturn("normalized question");
        when(rewrite.understand(eq("normalized question"), anyList(), anyBoolean(), eq("test-model"), any()))
                .thenReturn(new QueryRewriteService.RewriteResult(
                        QueryRewriteService.QueryIntent.KB_SEARCH, List.of("rephrased question")));
        when(retrieval.retrieveRouted(eq(expectedTargets), any(), anyList(), isNull(), any(), any())).thenReturn(List.of());
        var scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        try {
            var limits = new com.documind.repository.rerank.ResourceLimiter(4,4,4,4,8,1500,false);
            var pipeline = new com.documind.rag.retrieval.RetrievalPipeline(retrieval, terms, rewrite, prompts,
                    mock(com.documind.repository.rerank.JevDecisionClient.class), limits, client, models, properties);
            var service = new RagChatService(tasks, pipeline, prompts, history, client, models, properties,
                    Runnable::run, Runnable::run, scheduler, attachments, new RagTraceRecorder(traceMapper, json, TestIds.create()),
                    mock(com.documind.rag.service.ConversationSummaryDispatcher.class), limits, java.util.Optional.empty(), java.util.Optional.empty());
            service.start("user1", request);
            if (expectedTargets.isEmpty()) {
                verifyNoInteractions(retrieval, terms, rewrite);
            } else {
                verify(retrieval).retrieveRouted(eq(expectedTargets), any(), anyList(), isNull(), any(), any());
                verifyNoMoreInteractions(retrieval);
                verify(traceMapper).insertNode(argThat(node -> "RETRIEVAL".equals(node.nodeType())
                        && node.extraData().contains(json.valueToTree(request.kbIds()).toString())));
            }
            if (expectedTargets.isEmpty() || !attachmentText.isEmpty()) {
                verify(client).newCall(argThat(call -> call.modelId().equals("test-model")
                        && call.messages().stream().anyMatch(message -> message.content().contains("Explain this"))
                        && (attachmentText.isEmpty() || call.messages().stream()
                                .anyMatch(message -> message.content().contains(attachmentText)))));
                verify(tasks).complete("user1", "task", modelAnswer, List.of());
                verify(traceMapper).insertNode(argThat(node -> "LLM_PROVIDER".equals(node.nodeType())
                        && node.extraData().contains("test-model")));
            } else {
                verifyNoInteractions(client);
                verify(tasks).complete("user1", "task", "No supporting evidence was found in this knowledge base search.", List.of());
            }
            verify(traceMapper).insertNode(argThat(node -> "USER_TTFT".equals(node.nodeType())));
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void cancellingQueuedChatImmediatelyFreesDecoratedQueueSlot() throws Exception {
        var properties = new com.documind.rag.config.RagChatProperties();
        properties.setMaxConcurrentTasks(1);
        properties.setMaxQueuedTasks(1);
        var config = new com.documind.rag.config.RagExecutionConfiguration();
        var executor = config.chatExecutor(properties);
        executor.initialize();
        var scheduler = config.chatDeadlines();
        var gate = new java.util.concurrent.CountDownLatch(1);
        try {
            executor.execute(() -> {
                try { gate.await(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            var tasks = mock(ChatTaskService.class);
            var request = new RagChatRequest("Explain this", List.of("kb1"), "conv", "queued");
            when(tasks.begin("user1", request)).thenReturn(new ChatTaskService.Registration(
                    "conv", "task", "question", "answer", "RUNNING", true));
            when(tasks.state("user1", "task")).thenReturn(new ChatTaskService.State(
                    "conv", "task", "answer", "RUNNING", System.currentTimeMillis() + 30000));
            when(tasks.cancel(eq("user1"), eq("task"), any(), anyList())).thenReturn(true);
            var json = new ObjectMapper();
            var service = new RagChatService(tasks, mock(com.documind.rag.retrieval.RetrievalPipeline.class),
                    new com.documind.rag.prompt.RagPromptBuilder(properties, json),
                    mock(com.documind.rag.history.RagHistoryStore.class), mock(com.documind.repository.chat.ChatClient.class),
                    new com.documind.repository.embedding.config.AiModelProperties(), properties, executor, Runnable::run,
                    scheduler, mock(ChatAttachmentService.class), new RagTraceRecorder(mock(RagTraceMapper.class), json, TestIds.create()),
                    mock(com.documind.rag.service.ConversationSummaryDispatcher.class),
                    new com.documind.repository.rerank.ResourceLimiter(4,4,4,4,8,1500,false), java.util.Optional.empty(), java.util.Optional.empty());
            service.start("user1", request);
            assertEquals(1, executor.getQueueSize());
            service.stop("user1", "task");
            assertEquals(0, executor.getQueueSize());
            var next = executor.submit(UserContext::getUserId);
            gate.countDown();
            assertEquals("user1", next.get(5, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            gate.countDown();
            executor.shutdown();
            scheduler.shutdownNow();
        }
    }
}
