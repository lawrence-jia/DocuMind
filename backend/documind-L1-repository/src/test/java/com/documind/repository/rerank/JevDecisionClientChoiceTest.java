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
}
