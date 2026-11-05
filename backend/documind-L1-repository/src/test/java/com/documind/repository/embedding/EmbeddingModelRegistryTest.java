package com.documind.repository.embedding;

import com.documind.foundation.exceptions.ClientException;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.repository.embedding.impl.RoutingEmbeddingService;
import com.documind.repository.vector.config.RagVectorProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class EmbeddingModelRegistryTest {
    private AiModelProperties properties;
    private AiModelProperties.ModelCandidate candidate;
    private EmbeddingClient client;
    private EmbeddingModelRegistry registry;
    @BeforeEach void setup() {
        properties = new AiModelProperties(); candidate = new AiModelProperties.ModelCandidate();
        candidate.setId("chosen"); candidate.setModel("native-model"); candidate.setProvider("ollama");
        candidate.setDimension(3); candidate.setUrl("http://localhost:11434");
        properties.getEmbedding().setDefaultModel("chosen"); properties.getEmbedding().setCandidates(List.of(candidate));
        var vectors = new RagVectorProperties(); vectors.setDimension(3);
        client = mock(EmbeddingClient.class); when(client.provider()).thenReturn("ollama");
        registry = new EmbeddingModelRegistry(properties, vectors, List.of(client));
    }
    @Test void startupChecksConfiguredAndPhysicalDimensions() {
        var vectors = new RagVectorProperties();
        var models = mock(EmbeddingModelRegistry.class);
        var store = mock(com.documind.repository.vector.pg.PgVectorStoreAdmin.class);
        var check = new com.documind.repository.vector.pg.EmbeddingDimensionStartupCheck(vectors, models, store);
        check.run(null);
        verify(models).resolve(null);
        verify(store).requirePhysicalDimension(768);
        vectors.setDimension(1536);
        assertThrows(IllegalStateException.class, () -> check.run(null));
    }
    @Test void startupFailsWhenModelOrPhysicalDimensionIsInvalid() {
        var vectors = new RagVectorProperties();
        var models = mock(EmbeddingModelRegistry.class);
        var store = mock(com.documind.repository.vector.pg.PgVectorStoreAdmin.class);
        var check = new com.documind.repository.vector.pg.EmbeddingDimensionStartupCheck(vectors, models, store);
        when(models.resolve(null)).thenThrow(new ClientException("模型维度不匹配"));
        assertThrows(ClientException.class, () -> check.run(null));
        reset(models);
        doThrow(new IllegalStateException("数据库维度不匹配")).when(store).requirePhysicalDimension(768);
        assertThrows(IllegalStateException.class, () -> check.run(null));
    }
    @Test void productionDefaultsUse768Dimensions() {
        assertEquals(768, new RagVectorProperties().getDimension());
        assertEquals(768, new AiModelProperties.ModelCandidate().getDimension());
        assertEquals(768, com.documind.repository.vector.model.VectorSpaceSpec.builder().build().getDimension());
    }
    @Test void idOrNativeNameResolvesToCanonicalConfiguredId() {
        assertEquals("chosen", registry.resolve("chosen").candidate().getId());
        assertEquals("chosen", registry.resolve("native-model").candidate().getId());
    }
    @Test void omittedModelUsesConfiguredDefaultOnly() {
        assertEquals("chosen", registry.resolve(null).candidate().getId());
        properties.getEmbedding().setDefaultModel("missing");
        assertThrows(ClientException.class, () -> registry.resolve(null));
    }
    @Test void explicitUnknownModelDoesNotFallbackOrCallProvider() {
        var router = new RoutingEmbeddingService(registry, properties);
        assertThrows(ClientException.class, () -> router.embedBatch(List.of("text"), "missing"));
        verify(client, never()).embedBatch(anyList(), any());
    }
    @Test void disabledModelIsRejected() {
        candidate.setEnabled(false); assertThrows(ClientException.class, () -> registry.resolve("chosen"));
    }
    @Test void wrongDimensionsAreRejectedBeforeCallingProvider() {
        candidate.setDimension(2); assertThrows(ClientException.class, () -> registry.resolve("chosen"));
        verify(client, never()).embedBatch(anyList(), any());
    }
    @Test void missingProviderClientIsRejected() {
        candidate.setProvider("unimplemented"); assertThrows(ClientException.class, () -> registry.resolve("chosen"));
    }
    @Test void invalidProviderUrlIsRejected() {
        candidate.setUrl("file:///tmp/model"); assertThrows(ClientException.class, () -> registry.resolve("chosen"));
        candidate.setUrl(null); assertThrows(ClientException.class, () -> registry.resolve("chosen"));
    }
    @Test void validRoutingUsesExactlyTheSelectedCandidate() {
        when(client.embedBatch(anyList(), same(candidate))).thenReturn(List.of(List.of(1f,2f,3f)));
        assertEquals(List.of(List.of(1f,2f,3f)), new RoutingEmbeddingService(registry, properties).embedBatch(List.of("text"), "chosen"));
        verify(client).embedBatch(List.of("text"), candidate);
    }
}
