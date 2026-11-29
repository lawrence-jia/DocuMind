package com.documind.doc.parser;

import com.fasterxml.jackson.databind.*;

import java.security.MessageDigest;
import java.util.*;

public final class ExtractionResults {
    private ExtractionResults() {}

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static DocumentExtraction decode(JsonNode wire, String engine, ObjectMapper json)
            throws Exception {
        if (!wire.path("error").asText("").isBlank())
            throw new IllegalArgumentException(wire.path("error").asText());
        var blocks = new ArrayList<DocumentExtraction.SourceBlock>();
        for (var block : wire.path("source_blocks")) {
            var locator =
                    block.has("locator")
                            ? block.get("locator")
                            : json.readTree(block.path("locator_json").asText());
            blocks.add(
                    new DocumentExtraction.SourceBlock(
                            block.path("start").asInt(-1),
                            block.path("end").asInt(-1),
                            json.convertValue(locator, Map.class)));
        }
        var assets = new ArrayList<DocumentExtraction.Asset>();
        for (var asset : wire.path("image_refs")) {
            byte[] data = Base64.getDecoder().decode(asset.path("image_data").asText());
            assets.add(
                    new DocumentExtraction.Asset(
                            sha256(data),
                            asset.path("original_ref").asText(),
                            asset.path("mime_type").asText(),
                            asset.path("ocr_text").asText(),
                            asset.path("source_type").asText(),
                            data));
        }
        return new DocumentExtraction(
                wire.path("markdown_content").asText(),
                engine,
                wire.path("metadata").isObject()
                        ? json.convertValue(wire.get("metadata"), Map.class)
                        : Map.of(),
                blocks,
                assets);
    }
}
