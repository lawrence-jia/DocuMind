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
        verify(store).requirePhysicalDimension(1024);
        vectors.setDimension(1536);
        check.run(null);
        verify(store).requirePhysicalDimension(1536);
    }
    @Test void startupFailsWhenModelOrPhysicalDimensionIsInvalid() {
        var vectors = new RagVectorProperties();
        var models = mock(EmbeddingModelRegistry.class);
        var store = mock(com.documind.repository.vector.pg.PgVectorStoreAdmin.class);
        var check = new com.documind.repository.vector.pg.EmbeddingDimensionStartupCheck(vectors, models, store);
        when(models.resolve(null)).thenThrow(new ClientException("模型维度不匹配"));
        assertThrows(ClientException.class, () -> check.run(null));
        reset(models);
        doThrow(new IllegalStateException("数据库维度不匹配")).when(store).requirePhysicalDimension(1024);
        assertThrows(IllegalStateException.class, () -> check.run(null));
    }
    @Test void productionDefaultsUse1024Dimensions() {
        assertEquals(1024, new RagVectorProperties().getDimension());
        assertEquals(1024, new AiModelProperties.ModelCandidate().getDimension());
        assertEquals(1024, com.documind.repository.vector.model.VectorSpaceSpec.builder().build().getDimension());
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
    @Test void ingestionRetriesOnlyTheRateLimitedSlice() {
        properties.setEmbeddingBatchSize(1);
        properties.setEmbeddingIngestRateRetries(1);
        var first = List.of(1f,0f,0f);
        var second = List.of(0f,1f,0f);
        when(client.embedBatch(List.of("first"),candidate)).thenReturn(List.of(first));
        when(client.embedBatch(List.of("second"),candidate))
                .thenThrow(new EmbeddingClient.RateLimited("test",null))
                .thenReturn(List.of(second));
        try (var router = new RoutingEmbeddingService(registry, properties)) {
            assertEquals(List.of(first,second),router.embedBatch(List.of("first","second"),"chosen"));
        }
        verify(client).embedBatch(List.of("first"),candidate);
        verify(client,times(2)).embedBatch(List.of("second"),candidate);
    }
    @Test void queryAndLongRetryAfterFailWithoutReposting() {
        properties.setEmbeddingDynamicBatchEnabled(false);
        properties.setEmbeddingIngestRateRetries(4);
        when(client.embedBatch(anyList(),any()))
                .thenThrow(new EmbeddingClient.RateLimited("test","2"))
                .thenThrow(new EmbeddingClient.RateLimited("test","180"));
        try (var router = new RoutingEmbeddingService(registry, properties)) {
            assertThrows(EmbeddingClient.RateLimited.class, () -> router.embed("query","chosen"));
            assertThrows(EmbeddingClient.RateLimited.class, () -> router.embedBatch(List.of("doc"),"chosen"));
        }
        verify(client,times(2)).embedBatch(anyList(),any());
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
