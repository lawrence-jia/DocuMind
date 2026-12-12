package com.documind.doc.chunk.blockaware;

import com.documind.doc.parser.DocumentExtraction;
import com.documind.foundation.exceptions.ClientException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DocumentChunkingServiceTest {
    private final DocumentChunkingService service = new DocumentChunkingService(new ObjectMapper());

    @Test
    void emptyAndCleanupOnlyTextProduceNoChunks() {
        var document = new DocumentExtraction(" \n\u0000\uFEFF ", "simple", Map.of(), List.of(), List.of());
        assertTrue(service.splitDocument(document, service.resolve(null, null).options()).slices().isEmpty());
    }

    @Test
    void missingValuesUseStrategyDefaultsAndAreSavedExplicitly() {
        var defaults = service.resolve(null, null);
        assertEquals(AdaptiveOptions.from("auto", Map.of()), defaults.options());
        var configuration = service.resolve("heading", "{\"chunkSize\":1000,\"overlapSize\":0}");
        assertEquals(1000, configuration.options().chunkSize());
        assertEquals(0, configuration.options().overlapSize());
        assertEquals(configuration.options(), service.resolve("heading", configuration.json()).options());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "[]", "null", "{} {}", "{\"chunkSize\":1.5}", "{\"chunkSize\":\"200\"}",
            "{\"chunkSize\":null}", "{\"chunkSize\":2147483648}", "{\"chunkSize\":0}", "{\"chunkSize\":-1}",
            "{\"overlapSize\":-1}", "{\"rowsPerChunk\":20}", "{\"targetChars\":1400}"})
    void invalidConfigurationIsRejected(String config) {
        assertThrows(ClientException.class, () -> service.resolve("auto", config));
    }

    @ParameterizedTest
    @ValueSource(strings = {"semantic_magic", "fixed_size", "structure_aware", "legacy"})
    void unsupportedStrategiesAreRejected(String strategy) {
        assertThrows(ClientException.class, () -> service.resolve(strategy, "{}"));
    }
}
