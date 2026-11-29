package com.documind.rag;

import com.documind.foundation.context.*;
import com.documind.foundation.exceptions.*;
import com.documind.rag.controller.ConversationController;
import com.documind.rag.controller.vo.*;
import com.documind.rag.prompt.RagCitation;
import com.documind.rag.service.ConversationService;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ConversationControllerWebTest {
    final ConversationService service = mock(ConversationService.class);
    final com.documind.rag.service.RagChatService chat = mock(com.documind.rag.service.RagChatService.class);
    MockMvc mvc;

    @BeforeEach void setup() {
        UserContext.set(LoginUser.builder().userId("user").role("user").build());
        mvc = MockMvcBuilders.standaloneSetup(new ConversationController(service, chat))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @AfterEach void clear() { UserContext.clear(); }

    @Test void listUsesLoginIdentityAndKeepsArrayResponse() throws Exception {
        when(service.list("user", 1, 50)).thenReturn(List.of(new ConversationVO("conversation", "标题", new Date())));
        mvc.perform(get("/conversations").param("userId", "other"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data[0].conversationId").value("conversation"));
        verify(service).list("user", 1, 50);
    }

    @Test void historyIncludesPersistedStatusAndSources() throws Exception {
        var citation = new RagCitation(1, "kb", "doc", "chunk", "证据", 0.1, "事务指南.pdf", "pdf");
        when(service.history("user", "conversation", 2, 20)).thenReturn(List.of(new ConversationMessageVO(
                "message", "conversation", "assistant", "回答", null, null, new Date(), null,
                List.of(citation), "task", "SUCCESS", null, null, List.of(), List.of())));
        mvc.perform(get("/conversations/conversation/messages").param("page", "2").param("size", "20"))
                .andExpect(jsonPath("$.data[0].id").value("message"))
                .andExpect(jsonPath("$.data[0].status").value("SUCCESS"))
                .andExpect(jsonPath("$.data[0].sources[0].snippet").value("证据"))
                .andExpect(jsonPath("$.data[0].sources[0].docName").value("事务指南.pdf"))
                .andExpect(jsonPath("$.data[0].sources[0].fileType").value("pdf"));
    }

    @Test void renameAndDeleteNeverAcceptClientUserIdentity() throws Exception {
        mvc.perform(put("/conversations/conversation").contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"新标题\",\"userId\":\"other\"}"))
                .andExpect(jsonPath("$.code").value("0"));
        mvc.perform(delete("/conversations/conversation").param("userId", "other"))
                .andExpect(jsonPath("$.code").value("0"));
        verify(service).rename("user", "conversation", "新标题");
        verify(service).delete("user", "conversation");
    }

    @Test void invalidPagesAndTitlesAreRejectedBeforeServiceCalls() throws Exception {
        for (String query : List.of("page=0", "page=10001", "size=0", "size=201"))
            mvc.perform(get("/conversations?" + query)).andExpect(jsonPath("$.code").value("A000001"));
        for (String title : List.of("", "   ", "a".repeat(129)))
            mvc.perform(put("/conversations/conversation").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"title\":\"" + title + "\"}"))
                    .andExpect(jsonPath("$.code").value("A000001"));
        verifyNoInteractions(service);
    }

    @Test void titleLimitCountsUnicodeCodePoints() throws Exception {
        String title = "😀".repeat(128);
        mvc.perform(put("/conversations/conversation").contentType(MediaType.APPLICATION_JSON)
                .content(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of("title", title))))
                .andExpect(jsonPath("$.code").value("0"));
        verify(service).rename("user", "conversation", title);
    }

    @Test void missingUserContextCannotReachService() throws Exception {
        UserContext.clear();
        mvc.perform(get("/conversations")).andExpect(jsonPath("$.code").value("A000001"));
        verifyNoInteractions(service);
    }

    @Test void ownershipErrorsUseExistingBusinessResponseContract() throws Exception {
        doThrow(new ClientException("会话不存在或无权访问")).when(service).delete("user", "foreign");
        mvc.perform(delete("/conversations/foreign"))
                .andExpect(jsonPath("$.code").value("A000001"))
                .andExpect(jsonPath("$.message").value("会话不存在或无权访问"));
    }
}
