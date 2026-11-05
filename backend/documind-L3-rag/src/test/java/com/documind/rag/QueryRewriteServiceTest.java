package com.documind.rag;

import com.documind.rag.config.RagChatProperties;
import com.documind.rag.service.QueryRewriteService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.concurrent.CancellationException;
import static org.junit.jupiter.api.Assertions.*;

class QueryRewriteServiceTest {
    final RagChatProperties properties = new RagChatProperties();
    final QueryRewriteService service = new QueryRewriteService(properties, new ObjectMapper());

    @Test void parsesDeduplicatesAndLimitsQuestions() {
        properties.setMaxSearchQuestions(2);
        assertEquals(List.of("独立问题", "子问题"), service.rewrite("原问题", List.of(), "model",
                req -> "{\"rewrite\":\"独立问题\",\"sub_questions\":[\"独立问题\",\"子问题\",\"多余\"]}"));
    }
    @Test void invalidOutputAndFailureFallBackToOriginal() {
        assertEquals(List.of("原问题"), service.rewrite("原问题", List.of(), "model", req -> "not json"));
        assertEquals(List.of("原问题"), service.rewrite("原问题", List.of(), "model", req -> { throw new IllegalStateException(); }));
        assertEquals(List.of("原问题"), service.rewrite("原问题", List.of(), "model", req -> "{\"rewrite\":\"a\",\"sub_questions\":[1]}"));
    }
    @Test void cancellationNeverFallsBackToRetrieval() {
        assertThrows(CancellationException.class, () -> service.rewrite("原问题", List.of(), "model", req -> { throw new CancellationException(); }));
    }
    @Test void canDisableRewriteAndBoundSingleQuestion() {
        properties.setQueryRewriteEnabled(false);
        assertEquals(List.of("原问题"), service.rewrite("原问题", List.of(), "model", req -> { throw new AssertionError(); }));
        properties.setQueryRewriteEnabled(true);
        properties.setMaxSearchQuestions(1);
        assertEquals(List.of("a"), service.rewrite("原问题", List.of(), "model", req -> "{\"rewrite\":\"a\",\"sub_questions\":[\"b\"]}"));
    }
}
