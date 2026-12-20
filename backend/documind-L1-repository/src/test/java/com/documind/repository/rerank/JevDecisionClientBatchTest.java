package com.documind.repository.rerank;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class JevDecisionClientBatchTest {
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String startServer(AtomicInteger requestCount, List<JsonNode> capturedPayloads) throws IOException {
        return startServerWithDelay(requestCount, capturedPayloads, 0);
    }

    private String startServerWithDelay(AtomicInteger requestCount, List<JsonNode> capturedPayloads, long delayMs) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/systemone", exchange -> {
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = exchange.getRequestBody().readAllBytes();
            JsonNode req = json.readTree(body);
            capturedPayloads.add(req);
            requestCount.incrementAndGet();

            Map<String, Object> answers = new LinkedHashMap<>();
            JsonNode questions = req.path("questions");
            questions.fieldNames().forEachRemaining(name -> {
                JsonNode inst = questions.path(name).path("instructions");
                String title = inst.path("candidate_title").asText("");
                String query = inst.path("query").asText("");
                double score = 0.2;
                if ("hit-a".equals(title)) score = 0.95;
                else if ("hit-b".equals(title)) score = 0.88;
                else if ("miss".equals(title)) score = 0.05;
                else if (query.contains("yes")) score = 0.91;
                else if (query.contains("no")) score = 0.12;
                answers.put(name, Map.of("type", "noul", "noul", score));
            });

            byte[] out = json.writeValueAsString(Map.of("model", "jev-test", "answers", answers))
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/systemone";
    }

    @Test
    void nativeSelectionIsOneIsolatedPostAndRejectsAWrongModel() throws Exception {
        var requests = new AtomicInteger();
        List<JsonNode> payloads = new CopyOnWriteArrayList<>();
        var properties = new JevProperties();
        properties.setEnabled(true);
        properties.setUrl(startServer(requests, payloads));
        properties.setModel("jev-test");
        properties.setCrossUserBatchEnabled(true);
        properties.setIsolationDomain("shared");
        var limits = new ResourceLimiter(1, 1, 1, 1, 1, 30000, false);
        var state = Map.of("query", "question", "passages", List.of("first"));
        var questions = Map.of("select", Map.of("type", "choice"), "enough", Map.of("type", "noul"));
        try (var client = new JevDecisionClient(properties, json, new OkHttpClient(), limits)) {
            assertTrue(client.canRouteAgent());
            assertEquals(2, client.select(state, questions, 2000).size());
            assertEquals(1, requests.get());
            assertEquals(json.valueToTree(state), payloads.get(0).get("state"));
            assertEquals(json.valueToTree(questions), payloads.get(0).get("questions"));

            properties.setModel("different-model");
            assertThrows(IllegalStateException.class, () -> client.select(state, questions, 2000));
            assertFalse(limits.jev.call(client::canRouteAgent));
            properties.setAgentRoutingEnabled(false);
            assertFalse(client.canRouteAgent());
            properties.setAgentRoutingEnabled(true);
            properties.setProtocol("openai-chat");
            assertThrows(IllegalStateException.class, () -> client.select(state, questions, 2000));
            assertEquals(2, requests.get());
        }
    }

    @Test
    void aSlowSelectorReleasesItsPermitWithoutWaitingForTheNormalRankingTimeout() throws Exception {
        var properties = new JevProperties();
        properties.setEnabled(true);
        properties.setUrl(startServerWithDelay(new AtomicInteger(), new CopyOnWriteArrayList<>(), 500));
        properties.setModel("jev-test");
        var limits = new ResourceLimiter(1, 1, 1, 1, 1, 30000, false);
        try (var client = new JevDecisionClient(properties, json, new OkHttpClient(), limits)) {
            assertThrows(IllegalStateException.class, () -> client.select(Map.of(), Map.of(), 50));
            assertTrue(client.canRouteAgent());
            assertEquals(1, limits.jev.active().availablePermits());
            assertEquals(2, limits.jev.admission().availablePermits());
        }
    }

    @Test
    void coalescesConcurrentScoreWithContextCallsWithSharedState() throws Exception {
        AtomicInteger reqCount = new AtomicInteger();
        List<JsonNode> payloads = new CopyOnWriteArrayList<>();
        String url = startServerWithDelay(reqCount, payloads, 80);

        JevProperties props = new JevProperties();
        props.setEnabled(true);
        props.setProtocol("systemone");
        props.setUrl(url);
        props.setModel("@makers/jev");
        props.setCrossUserBatchEnabled(true);
        props.setIsolationDomain("tenant-shared");
        props.setCrossUserBatchMinSize(4);
        props.setCrossUserBatchMaxSize(50);
        props.setCrossUserBatchMinWaitMs(30);
        props.setCrossUserBatchMaxWaitMs(60);

        // Single permit forces req 0 in-flight while users A and B enqueue concurrently and coalesce into 1 HTTP request.
        ResourceLimiter limits = new ResourceLimiter(6, 1, 4, 4, 8, 1500, false);
        try (JevDecisionClient client = new JevDecisionClient(props, json, new OkHttpClient(), limits)) {
            var pool = Executors.newFixedThreadPool(3);
            try {
                var fSeed = pool.submit(() -> client.scoreWithContext(
                        "Seed Q", List.of(new JevDecisionClient.Candidate("miss", "seed")), List.of()));
                Thread.sleep(15L);
                var fA = pool.submit(() -> client.scoreWithContext(
                        "Question A",
                        List.of(new JevDecisionClient.Candidate("miss", "irrelevant A"),
                                new JevDecisionClient.Candidate("hit-a", "relevant A")),
                        List.of()));
                var fB = pool.submit(() -> client.scoreWithContext(
                        "Question B",
                        List.of(new JevDecisionClient.Candidate("miss", "irrelevant B"),
                                new JevDecisionClient.Candidate("hit-b", "relevant B")),
                        List.of()));

                fSeed.get(5, TimeUnit.SECONDS);
                var ranksA = fA.get(5, TimeUnit.SECONDS);
                var ranksB = fB.get(5, TimeUnit.SECONDS);
                assertEquals(1, ranksA.get(0).index());
                assertEquals(0.95, ranksA.get(0).score(), 1e-6);
                assertEquals(1, ranksB.get(0).index());
                assertEquals(0.88, ranksB.get(0).score(), 1e-6);
            } finally {
                pool.shutdownNow();
            }
        }
        assertEquals(2, reqCount.get(), "Expected 1 seed + 1 coalesced cross-user HTTP request");
        JsonNode state = json.readTree(payloads.get(1).path("state").asText());
        assertEquals("EVIDENCE_NECESSITY", state.path("task").asText());
        assertTrue(payloads.get(1).path("questions").path("item_0").path("instructions").has("original_question"));
    }

    @Test
    void coalescesConcurrentDecideCalls() throws Exception {
        AtomicInteger reqCount = new AtomicInteger();
        List<JsonNode> payloads = new CopyOnWriteArrayList<>();
        String url = startServerWithDelay(reqCount, payloads, 80);

        JevProperties props = new JevProperties();
        props.setEnabled(true);
        props.setProtocol("systemone");
        props.setUrl(url);
        props.setModel("@makers/jev");
        props.setCrossUserBatchEnabled(true);
        props.setIsolationDomain("tenant-shared");
        props.setCrossUserBatchMinSize(2);
        props.setCrossUserBatchMinWaitMs(30);
        props.setCrossUserBatchMaxWaitMs(60);

        ResourceLimiter limits = new ResourceLimiter(6, 1, 4, 4, 8, 1500, false);
        try (JevDecisionClient client = new JevDecisionClient(props, json, new OkHttpClient(), limits)) {
            var pool = Executors.newFixedThreadPool(3);
            try {
                var fSeed = pool.submit(() -> client.decide(JevTaskType.EVIDENCE_SUFFICIENCY, "say yes", List.of("seed")));
                Thread.sleep(15L);
                var fYes = pool.submit(() -> client.decide(JevTaskType.EVIDENCE_SUFFICIENCY, "say yes", List.of("ctx")));
                var fNo = pool.submit(() -> client.decide(JevTaskType.EVIDENCE_SUFFICIENCY, "say no", List.of("ctx")));

                assertTrue(fSeed.get(5, TimeUnit.SECONDS));
                assertTrue(fYes.get(5, TimeUnit.SECONDS));
                assertFalse(fNo.get(5, TimeUnit.SECONDS));
            } finally {
                pool.shutdownNow();
            }
        }
        assertEquals(2, reqCount.get(), "Expected 1 seed + 1 coalesced decide HTTP request");
    }

    @Test
    void disabledCrossUserBatchUsesLegacyPerUserState() throws Exception {
        AtomicInteger reqCount = new AtomicInteger();
        List<JsonNode> payloads = new CopyOnWriteArrayList<>();
        String url = startServer(reqCount, payloads);

        JevProperties props = new JevProperties();
        props.setEnabled(true);
        props.setProtocol("systemone");
        props.setUrl(url);
        props.setModel("@makers/jev");
        props.setCrossUserBatchEnabled(false);

        ResourceLimiter limits = new ResourceLimiter(6, 4, 4, 4, 8, 1500, false);
        try (JevDecisionClient client = new JevDecisionClient(props, json, new OkHttpClient(), limits)) {
            client.scoreWithContext("Legacy Q", List.of(new JevDecisionClient.Candidate("t", "body")), List.of());
        }
        assertEquals(1, reqCount.get());
        JsonNode state = json.readTree(payloads.get(0).path("state").asText());
        assertEquals("Legacy Q", state.path("original_question").asText());
        assertTrue(payloads.get(0).path("questions").has("candidate_0"));
    }

    @Test
    void openAiChatProtocolNeverActivatesCrossUserBatch() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger reqCount = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            reqCount.incrementAndGet();
            byte[] out = json.writeValueAsString(Map.of(
                    "choices", List.of(Map.of("message", Map.of("content", "{\"decision\":true}")))))
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();

        JevProperties props = new JevProperties();
        props.setEnabled(true);
        props.setProtocol("openai-chat");
        props.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
        props.setModel("deepseek");
        props.setCrossUserBatchEnabled(true);

        ResourceLimiter limits = new ResourceLimiter(6, 4, 4, 4, 8, 1500, false);
        try (JevDecisionClient client = new JevDecisionClient(props, json, new OkHttpClient(), limits)) {
            assertTrue(client.decide(JevTaskType.EVIDENCE_SUFFICIENCY, "q", List.of("c")));
        }
        assertEquals(1, reqCount.get());
    }

    @Test
    void defaultCrossUserBatchIsDisabledAndUnauthenticatedFallsBackToLegacyState() throws Exception {
        JevProperties defaults = new JevProperties();
        assertFalse(defaults.isCrossUserBatchEnabled());

        AtomicInteger reqCount = new AtomicInteger();
        List<JsonNode> payloads = new CopyOnWriteArrayList<>();
        String url = startServer(reqCount, payloads);

        JevProperties props = new JevProperties();
        props.setEnabled(true);
        props.setProtocol("systemone");
        props.setUrl(url);
        props.setModel("@makers/jev");
        props.setCrossUserBatchEnabled(true);
        // No isolationDomain and no UserContext -> must NOT cross-user batch.
        ResourceLimiter limits = new ResourceLimiter(6, 4, 4, 4, 8, 1500, false);
        try (JevDecisionClient client = new JevDecisionClient(props, json, new OkHttpClient(), limits)) {
            client.scoreWithContext("Anon Q", List.of(new JevDecisionClient.Candidate("t", "body")), List.of());
        }
        assertEquals(1, reqCount.get());
        JsonNode state = json.readTree(payloads.get(0).path("state").asText());
        assertEquals("Anon Q", state.path("original_question").asText());
    }
}
