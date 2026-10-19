package com.documind.doc.chunk.blockaware;

import java.util.Map;

// record在 java16引入，同时生成：构造函数，getter， equals/hashCode/toString
// record中的字段默认是 final
public record FixedSizeOptions(
        int chunkSize,
        int overlapSize
) implements ChunkingOptions {

    @Override
    public Map<String, Integer> toConfigMap(){
        return Map.of("chunkSize", chunkSize, "overlapSize", overlapSize);
    }
}