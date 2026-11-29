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
            model.setModel("bge-reranker");
            model.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/rerank");
            model.setApiKey("test-key");
            props.getRerank().setDefaultModel("r");
            props.getRerank().setCandidates(List.of(model));
            var rerank = new ConfiguredReranker(props, json, new OkHttpClient());
            var result = rerank.rank("query", List.of("source alpha", "source beta"));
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
}
