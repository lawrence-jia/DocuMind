package com.documind.doc.chunk.blockaware;

import java.util.Map;

public record TextBoundaryOptions(
        int targetChars,
        int overlapChars,
        int maxChars,
        int minChars
) implements  ChunkingOptions {
    public Map<String,Integer> toConfigMap(){
        return Map.of(
                "targetChars", targetChars,
                "overlapChars", overlapChars,
                "maxChars", maxChars,
                "minChars", minChars
        );
    }
}
