package com.documind.doc.chunk.blockaware;

import java.util.Map;

// record在 java16引入，同时生成：构造函数，getter， equals/hashCode/toString
// record中的字段默认是 final
public record FixedSizeOptions(
        int chunkSize,
        int overlapSize
) implements ChunkingOptions {

    public FixedSizeOptions {
        if (chunkSize != -1 && chunkSize <= 0) {
            throw new com.documind.foundation.exceptions.ClientException("chunkSize 必须是正整数，或使用 -1 表示不分块");
        }
        if (overlapSize < 0 || (chunkSize != -1 && overlapSize >= chunkSize)) {
            throw new com.documind.foundation.exceptions.ClientException("overlapSize 必须大于等于 0 且小于 chunkSize");
        }
        // 不分块时不存在相邻块，规范化为 0，避免保留一个看似生效的重叠量。
        if (chunkSize == -1) overlapSize = 0;
    }

    @Override
    public Map<String, Integer> toConfigMap(){
        return Map.of("chunkSize", chunkSize, "overlapSize", overlapSize);
    }
}