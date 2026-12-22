package com.documind.app.system;

import cn.dev33.satoken.exception.NotRoleException;
import cn.dev33.satoken.stp.StpUtil;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.RetrievalPatchService.Kind;
import com.documind.rag.config.RagChatProperties;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.repository.rerank.JevProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuntimeSettingsTest {
    @TempDir Path dir;
    private final ObjectMapper json = new ObjectMapper();

    private MockEnvironment environment() {
        return new MockEnvironment().withProperty("documind.settings-dir", dir.toString())
                .withProperty("documind.managed", "true")
                .withProperty("rag.jev.url", "https://models.example/v1")
                .withProperty("rag.jev.api-key", "test-original")
                .withProperty("ai.chat.default-model", "alpha")
                .withProperty("ai.chat.candidates[0].id", "alpha")
                .withProperty("ai.chat.candidates[0].url", "http://localhost:3434")
                .withProperty("ai.chat.candidates[0].model", "original")
                .withProperty("ai.chat.candidates[0].api-key", "another-key")
                .withProperty("ai.chat.candidates[1].id", "beta")
                .withProperty("ai.chat.candidates[1].enabled", "false");
    }

    private RuntimeSettings start(MockEnvironment env) {
        var settings = new RuntimeSettings();
        settings.setEnvironment(env);
        settings.postProcessBeanFactory(null);
        return settings;
    }

    @Test
    void pendingDoesNotAffectRunningSettingsAndActivationPreservesCandidateLists() throws Exception {
        var env = environment();
        var settings = start(env);
        var draft = settings.save("initial", Map.of("rag.jev.apiKey", json.valueToTree("replacement"),
                "rag.jev.agentRoutingEnabled", json.valueToTree(false),
                "rag.jev.batchSize", json.valueToTree(13), "rag.chat.topK", json.valueToTree(11),
                "ai.chat.alpha.model", json.valueToTree("updated")));
        assertThat(json.writeValueAsString(draft)).doesNotContain("test-original", "replacement", "another-key");
        assertThat(Binder.get(env).bindOrCreate("rag.jev", JevProperties.class).isAgentRoutingEnabled()).isTrue();
        assertThat(Binder.get(env).bindOrCreate("rag.jev", JevProperties.class).getBatchSize()).isEqualTo(20);
        assertThatThrownBy(() -> settings.discard("initial")).isInstanceOf(ClientException.class);
        assertThat(settings.apply(draft.revision()).applying()).isTrue();
        assertThatThrownBy(() -> settings.discard(draft.revision())).isInstanceOf(ClientException.class);
        Files.move(dir.resolve("pending.json"), dir.resolve("active.json"));
        Files.delete(dir.resolve("apply.request"));
        var next = environment();
        var started = start(next);
        var binder = Binder.get(next);
        assertThat(binder.bindOrCreate("rag.jev", JevProperties.class).getApiKey()).isEqualTo("replacement");
        assertThat(binder.bindOrCreate("rag.jev", JevProperties.class).isAgentRoutingEnabled()).isFalse();
        assertThat(binder.bindOrCreate("rag.jev", JevProperties.class).getBatchSize()).isEqualTo(13);
        assertThat(binder.bindOrCreate("rag.chat", RagChatProperties.class).getTopK()).isEqualTo(11);
        var candidates = binder.bindOrCreate("ai", AiModelProperties.class).getChat().getCandidates();
        assertThat(candidates).hasSize(2);
        assertThat(candidates.get(0).getApiKey()).isEqualTo("another-key");
        assertThat(candidates.get(0).getModel()).isEqualTo("updated");
        assertThat(candidates.get(1).getEnabled()).isFalse();
        var reset = started.save(draft.revision(), Map.of("rag.jev.apiKey", json.nullNode()));
        assertThat(reset.items()).filteredOn(RuntimeSettings.Item::pending).hasSize(1);
        assertThat(started.discard(reset.revision()).items()).noneMatch(RuntimeSettings.Item::pending);
    }

    @Test
    void endpointsRejectNonAdministratorsBeforeReadingOrWriting() {
        var service = mock(RuntimeSettings.class);
        var controller = new SettingsController(service);
        try (var auth = mockStatic(StpUtil.class)) {
            auth.when(() -> StpUtil.checkRole("admin")).thenThrow(mock(NotRoleException.class));
            assertThatThrownBy(controller::view).isInstanceOf(NotRoleException.class);
            assertThatThrownBy(() -> controller.save(null)).isInstanceOf(NotRoleException.class);
            assertThatThrownBy(() -> controller.apply(null)).isInstanceOf(NotRoleException.class);
            assertThatThrownBy(() -> controller.discard(null)).isInstanceOf(NotRoleException.class);
            verifyNoInteractions(service);
        }
    }

    @Test
    void onlyApprovedOriginsCanReceiveNewCredentials() throws Exception {
        var env = environment().withProperty("documind.settings-allowed-origins", "https://gateway.example");
        var settings = start(env);
        var url = json.valueToTree("https://gateway.example/v2");
        assertThatThrownBy(() -> settings.save("initial", Map.of("rag.jev.url", url)))
                .isInstanceOf(ClientException.class);
        var draft = settings.save("initial", Map.of("rag.jev.url", url, "rag.jev.apiKey", json.valueToTree("new-key")));
        assertThatThrownBy(() -> settings.save(draft.revision(), Map.of("rag.jev.url", json.nullNode())))
                .isInstanceOf(ClientException.class);
        assertThat(json.writeValueAsString(draft)).doesNotContain("new-key");
    }

    @Test
    void retiredGlobalOverridesCannotOptLibrariesIntoGeneralAnswers() throws Exception {
        Files.writeString(dir.resolve("active.json"), """
                {"revision":"v1","overrides":{"rag.chat.minimalAgentEnabled":false,
                "rag.chat.minimalAgentMaxSteps":3,"rag.chat.minimalAgentModel":"retired",
                "rag.chat.agenticMaxFollowUpRounds":2,"rag.chat.adaptiveEnabled":true,
                "rag.chat.adaptiveAllowKnowledge":true,"rag.chat.groundingMode":"OPEN","rag.chat.fallbackStrategy":"MODEL",
                "rag.chat.topK":13}}
                """);
        var env = environment();
        var view = start(env).view();
        var config = Binder.get(env).bindOrCreate("rag.chat", RagChatProperties.class);
        assertThat(config.getTopK()).isEqualTo(13);
        assertThat(config.getGroundingMode()).isEqualTo(RagChatProperties.GroundingMode.STRICT);
        assertThat(config.isMinimalAgentEnabled()).isFalse();
        assertThat(config.getMinimalAgentMaxSteps()).isEqualTo(3);
        assertThat(view.items()).anyMatch(item -> item.key().equals("rag.chat.minimalAgentEnabled"));
        assertThat(view.items()).noneMatch(item -> item.key().matches("rag[.]chat[.](minimalAgentModel|agentic|adaptive|groundingMode|fallbackStrategy).*"));
    }

    @Test
    void bindsIndexedFeedbackAndValueBasedOptions() throws Exception {
        var settings = start(environment());
        settings.save("initial", Map.of("rag.chat.feedbackKinds.wiki", json.valueToTree(true),
                "rag.trace.queue-capacity", json.valueToTree(256),
                "rag.chat.followUpEnabled", json.valueToTree(false),
                "rag.kb.schedule.scanDelayMs", json.valueToTree(12345)));
        Files.move(dir.resolve("pending.json"), dir.resolve("active.json"));
        var env = environment();
        start(env);
        assertThat(Binder.get(env).bindOrCreate("rag.chat", RagChatProperties.class).getFeedbackKinds()).containsExactly(Kind.wiki);
        assertThat(env.getProperty("rag.trace.queue-capacity", Integer.class)).isEqualTo(256);
        assertThat(Binder.get(env).bindOrCreate("rag.chat", RagChatProperties.class).isFollowUpEnabled()).isFalse();
        assertThat(env.getProperty("rag.kb.schedule.scan-delay-ms", Integer.class)).isEqualTo(12345);
    }

    @Test
    void refusesInvalidOrSensitiveChangesAtomically() {
        var settings = start(environment());
        Map.<String,Object>of("spring.datasource.password","new", "rag.jev.batchSize", 51,
                        "rag.jev.url", "https://elsewhere.example", "rag.jev.crossUserBatchMinSize", 51,
                        "rag.jev.crossUserBatchMaxWaitMs", 1, "rag.chat.temperature", "1.1",
                        "rag.chat.topK", 0, "ai.chat.alpha.enabled", false, "ai.chat.alpha.id", "changed",
                        "rag.jev.model", "$" + "{DB_PASSWORD}")
                .forEach((key, value) -> assertThatThrownBy(() ->
                        settings.save("initial", Map.of(key, json.valueToTree(value))))
                        .as(key).isInstanceOf(ClientException.class));
        assertThat(dir.resolve("pending.json")).doesNotExist();
    }
}
