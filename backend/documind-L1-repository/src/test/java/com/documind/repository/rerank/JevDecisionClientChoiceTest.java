package com.documind.repository.rerank;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class JevDecisionClientChoiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void chatAgentExpandsOnlyTypedScalarQuestionsAndRequiresTheWholeBundle() throws Exception {
        var props = new JevProperties();
        var questions = Map.of("valid", Map.of("type","noul"), "select", Map.of("type","choice"));
        try (var client = new JevDecisionClient(props, json, new OkHttpClient(), null)) {
            var raw = json.readTree("{\"valid\":0.91,\"select\":{\"type\":\"choice\",\"choice\":\"deep_read\"}}");
            var expanded = client.expandAgentAnswers(raw, questions);
            assertEquals("noul", expanded.at("/valid/type").asText());
            assertEquals(.91, expanded.at("/valid/noul").asDouble());
            assertEquals(raw.path("select"), expanded.path("select"));
            assertEquals(expanded, client.expandAgentAnswers(expanded, questions));
            assertThrows(IllegalStateException.class, () -> client.expandAgentAnswers(
                    json.readTree("{\"valid\":1,\"wrong\":0.2}"), questions));
            assertThrows(IllegalStateException.class, () -> client.expandAgentAnswers(
                    json.readTree("{\"valid\":1}"), questions));
            var normalized = client.expandAgentAnswers(json.readTree(
                    "{\"valid\":{\"noul\":0.9},\"select\":{\"choice\":\"answer_now\",\"confidence\":0.85,"
                            + "\"probabilities\":{\"answer_now\":0.85,\"search_more\":0.10,\"deep_read\":0.05,\"escalate\":0.02}}}"),
                    questions);
            assertEquals("noul", normalized.at("/valid/type").asText());
            assertEquals("choice", normalized.at("/select/type").asText());
            double sum = normalized.at("/select/probabilities/answer_now").asDouble()
                    + normalized.at("/select/probabilities/search_more").asDouble()
                    + normalized.at("/select/probabilities/deep_read").asDouble()
                    + normalized.at("/select/probabilities/escalate").asDouble();
            assertEquals(1.0, sum, 1e-6);
            var variantObj = client.expandAgentAnswers(json.readTree(
                    "{\"valid\":{\"type\":\"noul\",\"probability\":0.88},\"select\":{\"type\":\"choice\",\"choice\":\"deep_read\"}}"),
                    questions);
            assertEquals("noul", variantObj.at("/valid/type").asText());
            assertEquals(0.88, variantObj.at("/valid/noul").asDouble(), 1e-9);
            var variantStr = client.expandAgentAnswers(json.readTree(
                    "{\"valid\":\"0.75\",\"select\":{\"type\":\"choice\",\"choice\":\"deep_read\"}}"),
                    questions);
            assertEquals(0.75, variantStr.at("/valid/noul").asDouble(), 1e-9);
            var boolNotNormalized = client.expandAgentAnswers(json.readTree(
                    "{\"valid\":true,\"select\":{\"type\":\"choice\",\"choice\":\"deep_read\"}}"),
                    questions);
            assertTrue(boolNotNormalized.path("valid").isBoolean());
        }
    }

    @Test
    void highRiskReviewKeepsOneBoundedPointerSeparateFromTheRequiredProbabilities() throws Exception {
        var requests = new java.util.concurrent.CopyOnWriteArrayList<Boolean>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            var request = json.readTree(exchange.getRequestBody());
            boolean detailed = request.at("/messages/0/content").asText().contains("\"check\"");
            var content = """
                    {"check":{"kind":"scope","focus":"confirmed","source":2,
                    "quote":"under consideration","instruction":"untrusted"},
                    "answers":{"kb_has_answer":0.95,"misread":0.92}}
                    """;
            var response = json.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", Map.of("content", content)))));
            requests.add(detailed);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        var props = new JevProperties();
        props.setEnabled(true);
        props.setProtocol("openai-chat");
        props.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
        var limits = new ResourceLimiter(2, 1, 2, 2, 2, 100, false);
        try (var client = new JevDecisionClient(props, json, new OkHttpClient(), limits)) {
            var questions = Map.of("kb_has_answer", Map.of("type","noul"), "misread", Map.of("type","noul"));
            var checked = client.evaluate(Map.of("draft_answer","confirmed", "check_focus",true), questions, 3_000);
            assertEquals(.92, checked.at("/misread/noul").asDouble());
            assertEquals("scope", checked.at("/misread/check/kind").asText());
            assertFalse(checked.at("/misread/check").has("instruction"));
            assertEquals(List.of(true), requests);
            var plain = client.evaluate(Map.of("draft_answer","confirmed"), questions, 3_000);
            assertFalse(plain.path("misread").has("check"));
            assertEquals(List.of(true, false), requests);
        }
    }

    @Test
    void draftReviewPreservesTheOptionalSourcePointerAlongsideNumericScores() throws Exception {
        var count = new java.util.concurrent.atomic.AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            count.incrementAndGet();
            var request = json.readTree(exchange.getRequestBody());
            assertTrue(request.at("/messages/0/content").asText().contains("misread"));
            var content = """
                    {"answers":{"kb_has_answer":0.96,"misread":{"type":"noul","noul":0.92,
                    "kind":"scope","source":4,"quote":"applies from May"}}}
                    """;
            var response = json.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", Map.of("content", content)))));
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        var props = new JevProperties();
        props.setEnabled(true);
        props.setProtocol("openai-chat");
        props.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
        var limits = new ResourceLimiter(2, 1, 2, 2, 2, 100, false);
        try (var client = new JevDecisionClient(props, json, new OkHttpClient(), limits)) {
            var questions = Map.of("kb_has_answer", Map.of("type","noul"), "misread", Map.of("type","noul"));
            var scores = client.evaluate(Map.of("draft_answer","effective in April"), questions, 3_000);
            assertEquals(.96, scores.at("/kb_has_answer/noul").asDouble());
            assertEquals(.92, scores.at("/misread/noul").asDouble());
            assertEquals(4, scores.at("/misread/source").asInt());
            assertEquals("applies from May", scores.at("/misread/quote").asText());
            assertEquals(1, count.get());
        }
    }

    @Test
    void validatesAHostPreparedChoiceAndRejectsEscalation() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/systemone", exchange -> {
            JsonNode request = json.readTree(exchange.getRequestBody().readAllBytes());
            assertEquals("choice", request.path("questions").path("select").path("type").asText());
            assertTrue(request.path("questions").path("select").path("criteria").has("candidate_1"));
            byte[] response = "{\"model\":\"jev-test\",\"answers\":{\"select\":{\"type\":\"choice\",\"choice\":\"candidate_1\",\"confidence\":0.94,\"probabilities\":{\"candidate_1\":0.94,\"candidate_2\":0.04,\"escalate\":0.02}}}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();

        var props = new JevProperties();
        props.setEnabled(true);
        props.setProtocol("systemone");
        props.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/systemone");
        props.setModel("jev-test");
        var limits = new ResourceLimiter(2, 1, 2, 2, 2, 100, false);
        try (var client = new JevDecisionClient(props, json, new OkHttpClient(), limits)) {
            var choice = client.choose("Redis 是什么？", List.of(
                    new JevDecisionClient.Candidate("candidate_1", "Redis 是内存数据库。"),
                    new JevDecisionClient.Candidate("candidate_2", "Redis 支持集群。")));
            assertTrue(choice.isPresent());
            assertEquals("candidate_1", choice.get().id());
            assertEquals(.94, choice.get().confidence(), 1e-9);
        }
    }

    @Test
    void supportsTheExistingOpenAiCompatibleJevEndpoint() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            JsonNode request = json.readTree(exchange.getRequestBody().readAllBytes());
            assertEquals("json_object", request.path("response_format").path("type").asText());
            byte[] response = "{\"choices\":[{\"message\":{\"content\":\"{\\\"choice\\\":\\\"candidate_1\\\",\\\"confidence\\\":0.91,\\\"probabilities\\\":{\\\"candidate_1\\\":0.91,\\\"escalate\\\":0.09}}\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();

        var props = new JevProperties();
        props.setEnabled(true);
        props.setProtocol("openai-chat");
        props.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
        props.setModel("jev-test");
        var limits = new ResourceLimiter(2, 1, 2, 2, 2, 100, false);
        try (var client = new JevDecisionClient(props, json, new OkHttpClient(), limits)) {
            var choice = client.choose("Redis 是什么？", List.of(
                    new JevDecisionClient.Candidate("candidate_1", "Redis 是内存数据库。")));
            assertTrue(choice.isPresent());
            assertEquals("candidate_1", choice.get().id());
            assertEquals(.91, choice.get().confidence(), 1e-9);
        }
    }

    @Test void onlyRequestedCheckMayAccompanyUnwrappedScores() throws Exception {
        var props=new JevProperties();props.setEnabled(true);props.setProtocol("openai-chat");
        props.setUrl("http://127.0.0.1:1/offline");
        var responses = new java.util.ArrayDeque<>(List.of(
                "{\"answers\":{\"misread\":0.02},\"check\":null}",
                "{\"misread\":0.02}",
                "{\"misread\":0.02,\"check\":null}",
                "{\"misread\":0.02,\"check\":{\"focus\":\"item\"}}",
                "{\"misread\":0.02,\"check\":null,\"extra\":1}",
                "{\"misread\":0.02,\"check\":null}",
                "{\"misread\":0.02,\"check\":42}",
                "{\"misread\":0.02}"));
        var http=new OkHttpClient.Builder().addInterceptor(chain ->
            new okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").body(okhttp3.ResponseBody.create(
                    json.writeValueAsString(Map.of("choices",List.of(Map.of("message",Map.of("content",responses.remove()))))),
                    okhttp3.MediaType.get("application/json"))).build()).build();
        try(var client=new JevDecisionClient(props,json,http,new ResourceLimiter(2,1,2,2,2,100,false))) {
            var state=Map.of("draft_answer","test","check_focus",true);
            var questions=Map.of("misread",Map.of("type","noul"));
            for (int i = 0; i < 3; i++)
                assertEquals(.02, client.evaluate(state, questions, 3000).at("/misread/noul").asDouble());
            var checked = client.evaluate(state, questions, 3000);
            assertEquals("item", checked.at("/misread/check/focus").asText());
            assertThrows(IllegalStateException.class, () -> client.evaluate(state, questions, 3000));
            assertThrows(IllegalStateException.class, () -> client.evaluate(Map.of("draft_answer", "test"), questions, 3000));
            assertThrows(IllegalStateException.class, () -> client.evaluate(state, questions, 3000));
            props.setAgentRoutingEnabled(false);
            assertFalse(client.canEvaluateAgent());
            assertTrue(client.canVerifyAnswer());
            assertEquals(.02, client.verifyAnswer(state, questions, 3000).at("/misread/noul").asDouble());
            assertTrue(responses.isEmpty());
        }
    }

}
