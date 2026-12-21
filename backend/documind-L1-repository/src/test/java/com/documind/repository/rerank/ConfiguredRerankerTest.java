package com.documind.repository.rerank;

import static org.junit.jupiter.api.Assertions.*;

import com.documind.repository.embedding.config.AiModelProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import okhttp3.OkHttpClient;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.*;

class ConfiguredRerankerTest {
    @Test
    void agentSkipsExpiredCallsAndDoesNotRetryOrQueueBehindRateLimit() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rerank", exchange -> {
            calls.incrementAndGet();
            exchange.getResponseHeaders().add("Retry-After", "3");
            exchange.sendResponseHeaders(429, -1);
            exchange.close();
        });
        server.start();
        try {
            var props = new AiModelProperties();
            var model = new AiModelProperties.ModelCandidate();
            model.setId("r");
            model.setModel("model");
            model.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/rerank");
            props.getRerank().setDefaultModel("r");
            props.getRerank().setCandidates(List.of(model));
            var client = new ConfiguredReranker(props, new ObjectMapper(), new OkHttpClient());
            assertThrows(IllegalStateException.class, () -> client.rankForAgent("q", List.of("a"), System.nanoTime() - 1));
            assertEquals(0, calls.get());
            for (int i = 0; i < 2; i++) {
                assertThrows(IllegalStateException.class,
                        () -> client.rankForAgent("q", List.of("a"), System.nanoTime() + 5_000_000_000L));
            }
            assertEquals(1, calls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void textProtocolPreservesIndicesAndDoesNotTrustReturnedDocumentBodies() throws Exception {
        var json = new ObjectMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var captured = new ArrayList<String>();
        server.createContext(
                "/rerank",
                exchange -> {
                    captured.add(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    java.nio.charset.StandardCharsets.UTF_8));
                    byte[] body =
                            "{\"results\":[{\"index\":1,\"relevance_score\":0.9,\"document\":\"untrusted rewrite\"},{\"index\":0,\"relevance_score\":0.1}]}"
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    try (var output = exchange.getResponseBody()) {
                        output.write(body);
                    }
                });
        server.start();
        try {
            var props = new AiModelProperties();
            var model = new AiModelProperties.ModelCandidate();
            model.setId("r");
            model.setModel("BAAI/bge-reranker-v2-m3");
            model.setReturnDocuments(true);
            model.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/rerank");
            model.setApiKey("test-key");
            props.getRerank().setDefaultModel("r");
            props.getRerank().setCandidates(List.of(model));
            var rerank = new ConfiguredReranker(props, json, new OkHttpClient());
            var result = rerank.rank("query", List.of("source alpha", "source beta"));
            var payload = json.readTree(captured.get(0));
            assertTrue(payload.path("return_documents").asBoolean());
            assertEquals(2, payload.path("top_n").asInt());
            assertEquals(model.getModel(), payload.path("model").asText());
            assertEquals(
                    List.of(1, 0), result.stream().map(ConfiguredReranker.Rank::index).toList());
            assertEquals(
                    "source beta",
                    json.readTree(captured.get(0)).path("documents").get(1).asText());
            assertFalse(json.writeValueAsString(props).contains("test-key"));
            assertFalse(model.toString().contains("test-key"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void invalidIndicesFailSoCallerCanUseRrfFallback() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/rerank",
                exchange -> {
                    byte[] body = "{\"results\":[{\"index\":42,\"score\":0.9}]}".getBytes();
                    exchange.sendResponseHeaders(200, body.length);
                    try (var output = exchange.getResponseBody()) {
                        output.write(body);
                    }
                });
        server.start();
        try {
            var props = new AiModelProperties();
            var model = new AiModelProperties.ModelCandidate();
            model.setId("r");
            model.setModel("model");
            model.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/rerank");
            props.getRerank().setDefaultModel("r");
            props.getRerank().setCandidates(List.of(model));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            new ConfiguredReranker(props, new ObjectMapper(), new OkHttpClient())
                                    .rank("q", List.of("text")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesOnHttp429AndRecoversWithoutFallingBackToRrf() throws Exception {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/rerank",
                exchange -> {
                    int n = attempts.incrementAndGet();
                    if (n < 3) {
                        exchange.getResponseHeaders().add("Retry-After", "0");
                        byte[] err = "{\"error\":\"rate_limited\"}".getBytes();
                        exchange.sendResponseHeaders(429, err.length);
                        try (var output = exchange.getResponseBody()) {
                            output.write(err);
                        }
                        return;
                    }
                    byte[] body =
                            "{\"results\":[{\"index\":0,\"relevance_score\":0.85}]}"
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    try (var output = exchange.getResponseBody()) {
                        output.write(body);
                    }
                });
        server.start();
        try {
            var props = new AiModelProperties();
            var model = new AiModelProperties.ModelCandidate();
            model.setId("r");
            model.setModel("BAAI/bge-reranker-v2-m3");
            model.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/rerank");
            props.getRerank().setDefaultModel("r");
            props.getRerank().setCandidates(List.of(model));
            var rerank = new ConfiguredReranker(props, new ObjectMapper(), new OkHttpClient(), 5L);
            var ranked = rerank.rank("q", List.of("alpha"));
            assertEquals(3, attempts.get());
            assertEquals(1, ranked.size());
            assertEquals(0.85, ranked.get(0).score(), 1e-6);
        } finally {
            server.stop(0);
        }
    }
}
