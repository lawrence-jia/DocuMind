package com.documind.rag;

import com.documind.foundation.context.*;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.rag.controller.RagChatController;
import com.documind.rag.service.*;
import com.documind.rag.stream.RagEvents;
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
                .content("{\"question\":\"问题\",\"kbIds\":[\"kb\"],\"requestId\":\"request1\"}"))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());
        verify(chat).start(eq("user1"), any());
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
    @Test void invalidOrMultiKbRequestIsRejectedBeforeExecution() throws Exception {
        for (String body : List.of("{}", "{\"question\":\"q\",\"kbIds\":[\"a\",\"b\"],\"requestId\":\"id\"}"))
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
}
