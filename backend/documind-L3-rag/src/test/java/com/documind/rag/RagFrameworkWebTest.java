package com.documind.rag;

import com.documind.foundation.context.*;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.rag.controller.RagChatController;
import com.documind.rag.service.*;
import com.documind.rag.stream.RagEvents;
import com.documind.rag.trace.RagTraceMapper;
import com.documind.rag.trace.RagTraceRecorder;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.util.List;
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
    @Test void validChatStartsSseThroughTheOrchestrationBoundary() throws Exception {
        var result = mvc.perform(post("/rag/v3/chat").contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"问题\",\"kbIds\":[\"kb1\",\"kb2\"],\"requestId\":\"request1\"}"))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());
        verify(chat).start(eq("user1"), argThat(request -> request.kbIds().equals(List.of("kb1", "kb2"))));
        verifyNoInteractions(catalog);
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
    @Test void directChatUsesConversationHistoryAndNeverEntersRetrieval() {
        var json = new ObjectMapper();
        var tasks = mock(ChatTaskService.class);
        var routing = mock(IntentRoutingService.class);
        var retrieval = mock(com.documind.rag.retrieval.RagRetrievalService.class);
        var history = mock(com.documind.rag.history.RagHistoryStore.class);
        var terms = mock(QueryTermNormalizer.class);
        var rewrite = mock(QueryRewriteService.class);
        var attachments = mock(com.documind.rag.attachment.ChatAttachmentService.class);
        var client = mock(com.documind.repository.chat.ChatClient.class);
        var traceMapper = mock(RagTraceMapper.class);
        var models = new com.documind.repository.embedding.config.AiModelProperties();
        var properties = new com.documind.rag.config.RagChatProperties();
        var prompts = new com.documind.rag.prompt.RagPromptBuilder(properties, json);
        var request = new com.documind.rag.controller.dto.RagChatRequest("Explain this", List.of(), "conv", "id", List.of(), true);
        models.getChat().setDefaultModel("test-model");
        when(tasks.begin("user1", request)).thenReturn(new ChatTaskService.Registration(
                "conv", "task", "question", "answer", "RUNNING", true));
        when(tasks.state("user1", "task")).thenReturn(new ChatTaskService.State(
                "conv", "task", "answer", "RUNNING", System.currentTimeMillis() + 30000));
        when(tasks.complete("user1", "task", "Direct answer", List.of())).thenReturn(true);
        when(attachments.context("user1", "conv", "question")).thenReturn(
                new com.documind.rag.attachment.ChatAttachmentService.Context("", List.of()));
        when(history.load(eq("user1"), eq("conv"), eq("task"), anyInt())).thenReturn(
                new com.documind.rag.history.RagHistoryStore.History(List.of(), null, List.of(), false));
        when(client.newCall(any())).thenReturn(new com.documind.repository.chat.ChatClient.Call() {
            public void execute(com.documind.repository.chat.ChatClient.DeltaListener listener) {
                listener.onDelta("Direct answer");
            }
            public void cancel() {}
        });
        var scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        try {
            var service = new RagChatService(routing, tasks, retrieval, prompts, history, terms, rewrite,
                    json, client, models, properties, Runnable::run, scheduler, attachments,
                    new RagTraceRecorder(traceMapper, json));
            service.start("user1", request);
            verify(client).newCall(argThat(call -> call.modelId().equals("test-model")
                    && call.messages().stream().anyMatch(message -> message.content().contains("Explain this"))));
            verify(tasks).complete("user1", "task", "Direct answer", List.of());
            verify(traceMapper).insertNode(argThat(node -> "LLM_PROVIDER".equals(node.nodeType())
                    && node.extraData().contains("test-model")));
            verify(traceMapper).insertNode(argThat(node -> "USER_TTFT".equals(node.nodeType())));
            verifyNoInteractions(routing, retrieval, terms, rewrite);
        } finally {
            scheduler.shutdownNow();
        }
    }

}
