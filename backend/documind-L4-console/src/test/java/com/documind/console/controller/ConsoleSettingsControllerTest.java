package com.documind.console.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.documind.rag.config.RagChatProperties;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.repository.vector.config.RagVectorProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.web.servlet.MultipartProperties;
import org.springframework.util.unit.DataSize;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConsoleSettingsControllerTest {
    @Test void responseUsesBoundPropertiesAndDoesNotRevealCredentials() throws Exception {
        var models = new AiModelProperties();
        var model = new AiModelProperties.ChatModelCandidate();
        model.setId("chat-id");
        model.setProtocol("openai-compatible");
        model.setModel("chat-model");
        model.setUrl("https://user:secret-userinfo@model.example:8443/private-secret?key=query-secret#fragment-secret");
        model.setApiKey("secret-api-key");
        model.setEnabled(true);
        models.getChat().setDefaultModel("chat-id");
        models.getChat().setCandidates(List.of(model));
        var embedding = new AiModelProperties.ModelCandidate();
        embedding.setId("embedding-id");
        embedding.setModel("embedding-model");
        embedding.setProvider("ollama");
        embedding.setUrl("http://user:embedding-password@localhost:11434/embedding-secret?token=embedding-token");
        embedding.setDimension(768);
        models.getEmbedding().setDefaultModel("embedding-id");
        models.getEmbedding().setCandidates(List.of(embedding));
        var vectors = new RagVectorProperties();
        vectors.setDimension(768);
        var chat = new RagChatProperties();
        chat.setTopK(12);
        chat.setHistoryKeepTurns(4);
        chat.setQueryRewriteEnabled(false);
        chat.setMaxConcurrentTasks(7);
        var multipart = new MultipartProperties();
        multipart.setMaxFileSize(DataSize.ofMegabytes(13));
        multipart.setMaxRequestSize(DataSize.ofMegabytes(23));

        try (var auth = mockStatic(StpUtil.class)) {
            var response = new ConsoleSettingsController(models, vectors, chat, multipart).getSettings();
            auth.verify(() -> StpUtil.checkRole("admin"));
            String json = new ObjectMapper().writeValueAsString(response);
            var data = new ObjectMapper().readTree(json).path("data");
            assertEquals(768, data.path("rag").path("default").path("dimension").asInt());
            assertFalse(data.path("rag").has("defaultConfig"));
            assertEquals(12, data.path("rag").path("retrieval").path("topK").asInt());
            assertEquals(4, data.path("rag").path("memory").path("historyKeepTurns").asInt());
            assertFalse(data.path("rag").path("queryRewrite").path("enabled").asBoolean());
            assertEquals(7, data.path("rag").path("execution").path("maxConcurrentTasks").asInt());
            assertEquals(13L * 1024 * 1024, data.path("upload").path("maxFileSize").asLong());
            assertEquals(23L * 1024 * 1024, data.path("upload").path("maxRequestSize").asLong());
            assertEquals("https://model.example:8443", data.path("ai").path("chat").path("candidates").get(0).path("serviceOrigin").asText());
            assertTrue(data.path("ai").path("chat").path("candidates").get(0).path("apiKeyConfigured").asBoolean());
            assertEquals("http://localhost:11434", data.path("ai").path("embedding").path("candidates").get(0).path("serviceOrigin").asText());
            for (String secret : List.of("secret-userinfo", "private-secret", "query-secret", "fragment-secret", "secret-api-key", "embedding-password", "embedding-secret", "embedding-token")) {
                assertFalse(json.contains(secret));
            }
        }
    }

    @Test void invalidAddressIsNotEchoedAndMissingApiKeyIsNotAnError() {
        var models = new AiModelProperties();
        var model = new AiModelProperties.ChatModelCandidate();
        model.setUrl("file:///secret-local-path");
        model.setApiKey(" ");
        models.getChat().setCandidates(List.of(model));
        try (var auth = mockStatic(StpUtil.class)) {
            var candidate = new ConsoleSettingsController(models, new RagVectorProperties(), new RagChatProperties(), new MultipartProperties())
                    .getSettings().getData().ai().chat().candidates().get(0);
            assertNull(candidate.serviceOrigin());
            assertFalse(candidate.apiKeyConfigured());
        }
    }

    @Test void unauthorizedCannotReadSettings() {
        try (var auth = mockStatic(StpUtil.class)) {
            auth.when(() -> StpUtil.checkRole("admin")).thenThrow(new IllegalStateException("not admin"));
            var controller = new ConsoleSettingsController(new AiModelProperties(), new RagVectorProperties(), new RagChatProperties(), new MultipartProperties());
            assertThrows(IllegalStateException.class, controller::getSettings);
        }
    }
}
