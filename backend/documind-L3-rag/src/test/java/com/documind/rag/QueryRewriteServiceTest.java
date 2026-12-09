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

    @Test void understandParsesNonRetrievalIntentsWithoutRewritingQueries() {
        var greeting = service.understand("你好", List.of(), false, "model",
                req -> "{\"intent\":\"greeting\",\"rewrite\":\"\",\"sub_questions\":[]}");
        assertEquals(QueryRewriteService.QueryIntent.CHITCHAT, greeting.intent());
        assertFalse(greeting.needsRetrieval());
        assertEquals(List.of("你好"), greeting.queries());

        var chitchat = service.understand("讲个笑话", List.of(), false, "model",
                req -> "{\"intent\":\"chitchat\",\"rewrite\":\"\",\"sub_questions\":[]}");
        assertEquals(QueryRewriteService.QueryIntent.CHITCHAT, chitchat.intent());

        var summarize = service.understand("总结一下上面的话", List.of(), false, "model",
                req -> "{\"intent\":\"summarize\"}");
        assertEquals(QueryRewriteService.QueryIntent.SUMMARIZE, summarize.intent());

        for (String wire : List.of("attachment_only", "image_only", "doc_only")) {
            var att = service.understand("看看这个图", List.of(), true, "model",
                    req -> "{\"intent\":\"" + wire + "\"}");
            assertEquals(QueryRewriteService.QueryIntent.ATTACHMENT_ONLY, att.intent());
        }
    }

    @Test void understandDefaultsUnknownAndMalformedToKbSearch() {
        var unknown = service.understand("原问题", List.of(), false, "model",
                req -> "{\"intent\":\"unknown_intent\",\"rewrite\":\"改写问题\",\"sub_questions\":[]}");
        assertEquals(QueryRewriteService.QueryIntent.KB_SEARCH, unknown.intent());
        assertTrue(unknown.needsRetrieval());
        assertEquals(List.of("改写问题"), unknown.queries());

        var missing = service.understand("原问题", List.of(), false, "model",
                req -> "{\"rewrite\":\"改写问题\",\"sub_questions\":[]}");
        assertEquals(QueryRewriteService.QueryIntent.KB_SEARCH, missing.intent());
        assertEquals(List.of("改写问题"), missing.queries());

        var malformed = service.understand("原问题", List.of(), false, "model", req -> "not json");
        assertEquals(QueryRewriteService.QueryIntent.KB_SEARCH, malformed.intent());
        assertEquals(List.of("原问题"), malformed.queries());
    }

    @Test void disablingIntentRoutingForcesKbSearch() {
        properties.setIntentRoutingEnabled(false);
        var result = service.understand("你好", List.of(), false, "model",
                req -> "{\"intent\":\"chitchat\",\"rewrite\":\"你好\",\"sub_questions\":[]}");
        assertEquals(QueryRewriteService.QueryIntent.KB_SEARCH, result.intent());
        assertTrue(result.needsRetrieval());
        assertEquals(List.of("你好"), result.queries());
    }

    @Test void understandParsesNeedsAgentFlagSafely() {
        var complex = service.understand("对比两个版本的差旅例外条款", List.of(), false, "model",
                req -> "{\"intent\":\"kb_search\",\"needs_agent\":true,\"rewrite\":\"对比版本差旅例外\",\"sub_questions\":[\"V1例外\",\"V2例外\"]}");
        assertTrue(complex.needsAgent());

        var simple = service.understand("差旅标准是多少", List.of(), false, "model",
                req -> "{\"intent\":\"kb_search\",\"rewrite\":\"差旅标准\",\"sub_questions\":[]}");
        assertFalse(simple.needsAgent());

        var chat = service.understand("你好", List.of(), false, "model",
                req -> "{\"intent\":\"chitchat\",\"needs_agent\":true,\"rewrite\":\"\",\"sub_questions\":[]}");
        assertFalse(chat.needsAgent());
    }

    @Test void understandStripsMarkdownCodeFences() {
        var fenced = service.understand("原问题", List.of(), false, "model",
                req -> "```json\n{\"intent\":\"kb_search\",\"needs_agent\":true,\"rewrite\":\"围栏改写\",\"sub_questions\":[\"子问题\"]}\n```");
        assertEquals(QueryRewriteService.QueryIntent.KB_SEARCH, fenced.intent());
        assertTrue(fenced.needsAgent());
        assertEquals(List.of("围栏改写", "子问题"), fenced.queries());
    }

    @Test
    void parsesParallelAndBridgeQueryTypesCleanly() {
        var props = new RagChatProperties();
        var service = new QueryRewriteService(props, new ObjectMapper());
        var parallel = service.understand("Who is younger, A or B?", List.of(), false, "m",
                req -> "{\"intent\":\"kb_search\",\"query_type\":\"parallel\",\"rewrite\":\"A vs B\",\"sub_questions\":[\"A birth date\",\"B birth date\"]}");
        assertEquals(QueryRewriteService.QueryType.PARALLEL, parallel.queryType());
        assertEquals(List.of("A birth date", "B birth date", "A vs B"), parallel.queries());

        var bridge = service.understand("Where does X's wife work?", List.of(), false, "m",
                req -> "{\"intent\":\"kb_search\",\"query_type\":\"bridge\",\"rewrite\":\"X wife\",\"sub_questions\":[\"X biography\"]}");
        assertEquals(QueryRewriteService.QueryType.BRIDGE, bridge.queryType());
        assertEquals(List.of("X wife", "X biography"), bridge.queries());
    }
}
