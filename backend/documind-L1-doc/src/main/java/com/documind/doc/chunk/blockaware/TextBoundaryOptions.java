package com.documind.doc.chunk.blockaware;

import java.util.Map;

public record TextBoundaryOptions(
        int targetChars,
        int overlapChars,
        int maxChars,
        int minChars
) implements  ChunkingOptions {
    public TextBoundaryOptions {
        if (minChars <= 0 || minChars > targetChars || targetChars > maxChars) {
            throw new com.documind.foundation.exceptions.ClientException("分块长度必须满足 0 < minChars <= targetChars <= maxChars");
        }
        if (overlapChars < 0 || overlapChars >= targetChars) {
            throw new com.documind.foundation.exceptions.ClientException("overlapChars 必须大于等于 0 且小于 targetChars");
        }
    }

    public Map<String,Integer> toConfigMap(){
        return Map.of(
                "targetChars", targetChars,
                "overlapChars", overlapChars,
                "maxChars", maxChars,
                "minChars", minChars
        );
    }
}
