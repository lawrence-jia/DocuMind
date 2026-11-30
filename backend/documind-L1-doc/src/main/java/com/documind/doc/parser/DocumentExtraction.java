package com.documind.doc.parser;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;
import java.util.Map;

/** Extracted source elements; ranges use Unicode code points, never UTF-16 offsets. */
public record DocumentExtraction(
        String markdown,
        String engine,
        Map<String, Object> metadata,
        List<SourceBlock> sourceBlocks,
        List<Asset> assets) {
    public record SourceBlock(int start, int end, Map<String, Object> locator) {}

    public record Asset(
            String id,
            String originalRef,
            String mimeType,
            String ocrText,
            String sourceType,
            @JsonIgnore byte[] data) {}
}
