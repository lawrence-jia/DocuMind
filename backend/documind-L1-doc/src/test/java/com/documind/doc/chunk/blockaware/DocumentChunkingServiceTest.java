package com.documind.doc.chunk.blockaware;

import com.documind.foundation.exceptions.ClientException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class DocumentChunkingServiceTest {
    private final DocumentChunkingService service = new DocumentChunkingService(new ObjectMapper());

    @Test void fixedWindowsHonorSizeAndOverlapIncludingLongSingleParagraph() {
        String text = "0123456789".repeat(120);
        var config = service.resolve("fixed_size", "{\"chunkSize\":500,\"overlapSize\":50}");
        var chunks = service.split(text, config.options());
        assertEquals(List.of(text.substring(0, 500), text.substring(450, 950), text.substring(900)), chunks);
        assertEquals(6, service.split(text, new FixedSizeOptions(200, 0)).size());
    }

    @Test void zeroOverlapAndExactBoundaryDoNotCreateExtraChunk() {
        assertEquals(List.of("abcd", "efgh"), service.split("abcdefgh", new FixedSizeOptions(4, 0)));
        assertEquals(List.of("abcd"), service.split("abcd", new FixedSizeOptions(4, 3)));
    }

    @Test void chineseEnglishEmojiAreCountedWithoutBreakingSurrogatePairs() {
        assertEquals(List.of("中a😀", "😀文b", "b🚀"), service.split("中a😀文b🚀", new FixedSizeOptions(3, 1)));
    }

    @Test void noChunkPreservesWholeNormalizedTextAndNormalizesOverlap() {
        var config = service.resolve("fixed_size", "{\"chunkSize\":-1,\"overlapSize\":128}");
        assertEquals(new FixedSizeOptions(-1, 0), config.options());
        assertEquals(List.of("甲\n\n乙"), service.split("甲\r\n\r\n乙", config.options()));
    }

    @Test void emptyAndCleanupOnlyTextProduceNoChunks() {
        assertTrue(service.split(null, new FixedSizeOptions(10, 0)).isEmpty());
        assertTrue(service.split(" \n\u0000\uFEFF ", new FixedSizeOptions(10, 0)).isEmpty());
    }

    @Test void boundaryStrategyPrefersParagraphAndHonorsOverlap() {
        var chunks = service.split("aaaaaa\n\nbbbbbb\n\ncccccc", new TextBoundaryOptions(10, 2, 14, 4));
        assertEquals(List.of("aaaaaa\n\n", "\n\nbbbbbb\n\n", "\n\ncccccc"), chunks);
    }

    @Test void boundaryStrategyCutsLongParagraphAndKeepsAllText() {
        String text = "中".repeat(113);
        var chunks = service.split(text, new TextBoundaryOptions(20, 3, 25, 8));
        assertTrue(chunks.stream().allMatch(c -> c.length() <= 25));
        String rebuilt = chunks.get(0);
        for (int i = 1; i < chunks.size(); i++) rebuilt += chunks.get(i).substring(3);
        assertEquals(text, rebuilt);
        assertTrue(chunks.get(chunks.size() - 1).length() >= 8);
    }

    @Test void extremeValidOverlapAlwaysAdvances() {
        var chunks = service.split("abcdefg。hijklmnop。qrstuvwxyz", new TextBoundaryOptions(5, 4, 8, 1));
        assertTrue(chunks.size() <= 27);
        assertTrue(chunks.stream().allMatch(c -> c.codePointCount(0, c.length()) <= 8));
    }

    @Test void missingValuesUseStrategyDefaultsAndAreSavedExplicitly() {
        var fixed = service.resolve(null, null);
        assertEquals(AdaptiveOptions.from("auto",java.util.Map.of()), fixed.options());
        var boundary = service.resolve("structure_aware", "{\"targetChars\":1000,\"overlapChars\":0}");
        assertEquals(new TextBoundaryOptions(1000, 0, 1800, 600), boundary.options());
        assertEquals(boundary.options(), service.resolve("structure_aware", boundary.json()).options());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "[]", "null", "{} {}", "{\"chunkSize\":1.5}", "{\"chunkSize\":\"200\"}",
            "{\"chunkSize\":null}", "{\"chunkSize\":2147483648}", "{\"chunkSize\":0}", "{\"chunkSize\":-2}",
            "{\"overlapSize\":-1}", "{\"chunkSize\":100,\"overlapSize\":100}", "{\"rowsPerChunk\":20}"})
    void invalidConfigurationIsRejected(String config) {
        assertThrows(ClientException.class, () -> service.resolve("fixed_size", config));
    }

    @Test void unknownStrategyAndContradictoryBoundaryLengthsAreRejected() {
        assertThrows(ClientException.class, () -> service.resolve("semantic_magic", "{}"));
        assertThrows(ClientException.class, () -> service.resolve("structure_aware", "{\"minChars\":2000}"));
        assertThrows(ClientException.class, () -> service.resolve("structure_aware", "{\"overlapChars\":1400}"));
    }
}
