package com.documind.repository.chat;

import com.documind.foundation.config.HttpClientConfig;
import com.documind.foundation.exceptions.ClientException;
import com.documind.repository.chat.client.OpenAiCompatibleChatAdapter;
import com.documind.repository.embedding.config.AiModelProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConfiguredChatClientTest {
    final AiModelProperties properties = new AiModelProperties();
    final ChatProtocolAdapter adapter = mock(ChatProtocolAdapter.class);
    final ChatRequest request = new ChatRequest("alias", List.of(new ChatMessage(ChatMessage.Role.USER, "问题")), 100);

    AiModelProperties.ChatModelCandidate model() {
        var model = new AiModelProperties.ChatModelCandidate();
        model.setId("alias");
        model.setProtocol("openai-compatible");
        model.setModel("actual-provider-model");
        model.setUrl("http://localhost:11434/v1");
        return model;
    }

    ConfiguredChatClient client() {
        when(adapter.protocol()).thenReturn("openai-compatible");
        return new ConfiguredChatClient(properties, List.of(adapter));
    }

    @Test void configuredAliasChoosesProtocolAndPassesActualModelConfiguration() {
        var model = model();
        properties.getChat().setCandidates(List.of(model));
        var call = mock(ChatClient.Call.class);
        when(adapter.newCall(request, model)).thenReturn(call);
        assertSame(call, client().newCall(request));
        verify(adapter).newCall(request, model);
    }

    @Test void multipleModelsKeepIndependentCredentialsAndNeverFallBackToDefault() {
        var first = model();
        first.setApiKey("first-key");
        var second = model();
        second.setId("second");
        second.setModel("second-provider-model");
        second.setApiKey("second-key");
        properties.getChat().setDefaultModel("alias");
        properties.getChat().setCandidates(List.of(first, second));
        var client = client();
        var secondRequest = new ChatRequest("second", request.messages(), 100);
        client.newCall(request);
        client.newCall(secondRequest);
        verify(adapter).newCall(request, first);
        verify(adapter).newCall(secondRequest, second);
        assertThrows(ClientException.class, () -> client.newCall(new ChatRequest("missing", request.messages(), 100)));
        verifyNoMoreInteractions(ignoreStubs(adapter));
    }

    @Test void missingUnknownDisabledDuplicateAndUnsupportedModelsNeverReachProvider() {
        var client = client();
        assertThrows(ClientException.class, () -> client.newCall(request));
        var model = model();
        properties.getChat().setCandidates(List.of(model));
        assertThrows(ClientException.class, () -> client.newCall(new ChatRequest("unknown", request.messages(), 100)));
        model.setEnabled(false);
        assertThrows(ClientException.class, () -> client.newCall(request));
        model.setEnabled(true);
        properties.getChat().setCandidates(List.of(model, model));
        assertThrows(ClientException.class, () -> client.newCall(request));
        properties.getChat().setCandidates(List.of(model));
        model.setProtocol("unsupported");
        assertThrows(ClientException.class, () -> client.newCall(request));
        verify(adapter, never()).newCall(any(), any());
    }

    @Test void keysAreAbsentFromJsonGsonAndConfigurationToString() throws Exception {
        var model = model();
        model.setApiKey("secret-test-token");
        properties.getChat().setCandidates(List.of(model));
        assertFalse(new ObjectMapper().writeValueAsString(properties).contains("secret-test-token"));
        assertFalse(new Gson().toJson(properties).contains("secret-test-token"));
        assertFalse(properties.toString().contains("secret-test-token"));
        assertEquals("secret-test-token", model.getApiKey());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AiModelProperties.class)
    @Import({ConfiguredChatClient.class, OpenAiCompatibleChatAdapter.class, HttpClientConfig.class})
    static class Wiring { }

    @Test void springBindsIndependentChatConfigurationAndWiresRealClientWithoutNetwork() {
        new ApplicationContextRunner().withUserConfiguration(Wiring.class).withPropertyValues(
                "ai.chat.default-model=alias", "ai.chat.candidates[0].id=alias",
                "ai.chat.candidates[0].protocol=openai-compatible", "ai.chat.candidates[0].model=provider-model",
                "ai.chat.candidates[0].url=http://localhost:11434/v1", "ai.chat.candidates[0].api-key=secret-test-token",
                "ai.chat.candidates[0].connect-timeout-seconds=3", "ai.chat.candidates[0].read-timeout-seconds=5",
                "ai.chat.candidates[0].call-timeout-seconds=10", "ai.chat.candidates[0].max-tokens-field=max_completion_tokens"
        ).run(context -> {
            assertNull(context.getStartupFailure());
            var bound = context.getBean(AiModelProperties.class);
            assertEquals("alias", bound.getChat().getDefaultModel());
            var model = bound.getChat().getCandidates().get(0);
            assertEquals("secret-test-token", model.getApiKey());
            assertEquals(3, model.getConnectTimeoutSeconds());
            assertEquals("max_completion_tokens", model.getMaxTokensField());
            assertTrue(bound.getEmbedding().getCandidates().isEmpty());
            var call = context.getBean(ChatClient.class).newCall(request);
            call.cancel();
        });
    }

    @Test void configurationExampleBindsEnvironmentPlaceholdersWithoutCallingModel() throws Exception {
        var path = java.nio.file.Path.of(System.getProperty("basedir"))
                .resolve("../documind-L5-app/src/main/resources/application-chat.example").normalize();
        var source = new org.springframework.boot.env.YamlPropertySourceLoader()
                .load("chat-example", new org.springframework.core.io.FileSystemResource(path)).get(0);
        new ApplicationContextRunner().withUserConfiguration(Wiring.class)
                .withInitializer(context -> context.getEnvironment().getPropertySources().addLast(source))
                .withPropertyValues("CHAT_MODEL_ID=alias", "CHAT_MODEL_ENABLED=true",
                        "CHAT_API_BASE_URL=http://localhost:11434/v1", "CHAT_MODEL_NAME=actual-provider-model",
                        "CHAT_API_KEY=secret-test-token")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    var bound = context.getBean(AiModelProperties.class);
                    assertEquals("alias", bound.getChat().getDefaultModel());
                    assertEquals("actual-provider-model", bound.getChat().getCandidates().get(0).getModel());
                    assertEquals("secret-test-token", bound.getChat().getCandidates().get(0).getApiKey());
                    context.getBean(ChatClient.class).newCall(request).cancel();
                });
    }

    @Test void invalidUrlsAndKeysAreRejectedWithoutReflectingCredentials() {
        var real = new OpenAiCompatibleChatAdapter(new okhttp3.OkHttpClient());
        for (String url : List.of("invalid-secret-url", "ftp://localhost/v1", "http://user:secret@localhost/v1",
                "http://localhost/v1?secret=value", "http://localhost/v1#secret")) {
            var model = model();
            model.setUrl(url);
            var failure = assertThrows(ClientException.class, () -> real.newCall(request, model));
            assertFalse(failure.toString().contains("secret"));
        }
        for (String key : List.of("secret\r\nheader", "secret token", "密钥")) {
            var model = model();
            model.setApiKey(key);
            var failure = assertThrows(ClientException.class, () -> real.newCall(request, model));
            assertFalse(failure.toString().contains(key));
        }
    }

    @Test void finiteTimeoutsAndBoundedStreamLimitsAreRequired() {
        var real = new OpenAiCompatibleChatAdapter(new okhttp3.OkHttpClient());
        List<java.util.function.Consumer<AiModelProperties.ChatModelCandidate>> invalid = List.of(
                m -> m.setConnectTimeoutSeconds(0), m -> m.setReadTimeoutSeconds(0),
                m -> m.setCallTimeoutSeconds(3601), m -> m.setMaxEventBytes(0),
                m -> m.setMaxResponseBytes(1), m -> m.setMaxResponseBytes(67_108_865),
                m -> m.setMaxTokensField("unexpected"), m -> m.setMaxTokensField(null), m -> m.setModel(""));
        for (var change : invalid) {
            var model = model();
            change.accept(model);
            assertThrows(ClientException.class, () -> real.newCall(request, model));
        }
    }

    @Test void privateEnvFileCanBeImportedAsPropertiesWithoutExportingVariables(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var env = directory.resolve(".env.local");
        java.nio.file.Files.writeString(env, "CHAT_MODEL_ID=alias\nCHAT_API_KEY=test-local-key\n"
                + "CHAT_API_BASE_URL=http://localhost:11434/v1\nCHAT_MODEL_NAME=provider-model\n");
        new ApplicationContextRunner().withUserConfiguration(Wiring.class)
                .withInitializer(new org.springframework.boot.test.context.ConfigDataApplicationContextInitializer())
                .withPropertyValues("spring.config.import=" + env.toUri() + "[.properties]",
                        "ai.chat.default-model=${CHAT_MODEL_ID}", "ai.chat.candidates[0].id=${CHAT_MODEL_ID}",
                        "ai.chat.candidates[0].protocol=openai-compatible",
                        "ai.chat.candidates[0].url=${CHAT_API_BASE_URL}", "ai.chat.candidates[0].model=${CHAT_MODEL_NAME}",
                        "ai.chat.candidates[0].api-key=${CHAT_API_KEY}")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    var bound = context.getBean(AiModelProperties.class);
                    assertEquals("alias", bound.getChat().getDefaultModel());
                    assertEquals("test-local-key", bound.getChat().getCandidates().get(0).getApiKey());
                    assertEquals("provider-model", bound.getChat().getCandidates().get(0).getModel());
                    context.getBean(ChatClient.class).newCall(request).cancel();
                });
    }

    @Test void emptyChatConfigurationDoesNotBreakApplicationButCannotGenerate() {
        new ApplicationContextRunner().withUserConfiguration(Wiring.class).run(context -> {
            assertNull(context.getStartupFailure());
            assertThrows(ClientException.class, () -> context.getBean(ChatClient.class).newCall(request));
        });
    }
}
