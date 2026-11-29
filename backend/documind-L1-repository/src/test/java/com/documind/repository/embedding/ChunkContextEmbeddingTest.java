package com.documind.repository.embedding;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class ChunkContextEmbeddingTest {
    @Test
    void repeatedTableHeaderIsEmbeddedWithoutChangingSourceBackedStoredContent() {
        var provider = mock(EmbeddingService.class);
        when(provider.embedBatch(List.of("| Item | Amount |\n\n| apple | 12345 |"), "model"))
                .thenReturn(List.of(List.of(1f, 0f)));
        var service = new ChunkEmbeddingService(provider);
        var result =
                service.embedChunks(
                        List.of(
                                new ChunkEmbeddingService.ChunkItem(
                                        "chunk",
                                        1,
                                        "| apple | 12345 |",
                                        Map.of("doc_id", "doc"),
                                        "| Item | Amount |\n\n| apple | 12345 |")),
                        "model",
                        2);
        assertEquals("| apple | 12345 |", result.get(0).content());
        assertEquals("doc", result.get(0).metadata().get("doc_id"));
        verify(provider).embedBatch(List.of("| Item | Amount |\n\n| apple | 12345 |"), "model");
    }
}
