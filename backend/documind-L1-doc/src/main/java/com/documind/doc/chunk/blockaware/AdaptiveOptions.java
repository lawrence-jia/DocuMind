package com.documind.doc.chunk.blockaware;

import com.documind.foundation.exceptions.ClientException;

import java.util.*;

/**
 * Character/rune budgets follow WeKnora SplitterConfig; tokenLimit is an estimate, never a
 * tokenizer.
 */
public record AdaptiveOptions(
        String strategy,
        int chunkSize,
        int overlapSize,
        int tokenLimit,
        boolean enableParentChild,
        int parentChunkSize,
        int childChunkSize,
        List<String> separators,
        List<String> languages)
        implements ChunkingOptions {
    public AdaptiveOptions {
        if (chunkSize < 1 || chunkSize > 100_000 || overlapSize < 0 || overlapSize > 100_000)
            throw new ClientException("chunkSize 必须为 1–100000，overlapSize 必须为 0–100000（实际最多为块长一半）");
        if (tokenLimit < 0 || tokenLimit > 100_000)
            throw new ClientException("tokenLimit 必须为 0–100000");
        if (parentChunkSize < 1
                || parentChunkSize > 100_000
                || childChunkSize < 1
                || childChunkSize > parentChunkSize)
            throw new ClientException("父块长度必须为 1–100000，子块必须为正数且不大于父块");
        separators = List.copyOf(separators);
        languages = List.copyOf(languages);
        if (separators.size() > 16
                || separators.stream().anyMatch(s -> s.isEmpty() || s.length() > 32))
            throw new ClientException("分隔符最多 16 个，每项长度为 1–32");
        if (languages.size() > 4
                || languages.stream().anyMatch(s -> !Set.of("zh", "en", "de", "mixed").contains(s)))
            throw new ClientException("语言仅支持 zh、en、de、mixed");
    }

    public static AdaptiveOptions from(String strategy, Map<String, Object> values) {
        var allowed =
                Set.of(
                        "chunkSize",
                        "overlapSize",
                        "tokenLimit",
                        "enableParentChild",
                        "parentChunkSize",
                        "childChunkSize",
                        "separators",
                        "languages");
        if (!allowed.containsAll(values.keySet())) throw new ClientException("自适应分块配置包含不支持的字段");
        return new AdaptiveOptions(
                strategy,
                integer(values, "chunkSize", 512),
                integer(values, "overlapSize", values.containsKey("chunkSize") ? 0 : 80),
                integer(values, "tokenLimit", 0),
                bool(values, "enableParentChild", false),
                integer(values, "parentChunkSize", 4096),
                integer(values, "childChunkSize", 384),
                strings(values, "separators", List.of("\n\n", "\n", "。")),
                strings(values, "languages", List.of()));
    }

    private static int integer(Map<String, Object> values, String key, int fallback) {
        if (!values.containsKey(key)) return fallback;
        Object value = values.get(key);
        if (!(value instanceof Number n) || n.doubleValue() != n.intValue())
            throw new ClientException(key + " 必须为整数");
        return n.intValue();
    }

    private static boolean bool(Map<String, Object> values, String key, boolean fallback) {
        if (!values.containsKey(key)) return fallback;
        if (!(values.get(key) instanceof Boolean b)) throw new ClientException(key + " 必须为布尔值");
        return b;
    }

    private static List<String> strings(
            Map<String, Object> values, String key, List<String> fallback) {
        if (!values.containsKey(key)) return fallback;
        if (!(values.get(key) instanceof List<?> list)
                || list.stream().anyMatch(s -> !(s instanceof String)))
            throw new ClientException(key + " 必须为字符串数组");
        return list.stream().map(String.class::cast).toList();
    }

    public Map<String, Object> toConfigMap() {
        return Map.of(
                "chunkSize",
                chunkSize,
                "overlapSize",
                overlapSize,
                "tokenLimit",
                tokenLimit,
                "enableParentChild",
                enableParentChild,
                "parentChunkSize",
                parentChunkSize,
                "childChunkSize",
                childChunkSize,
                "separators",
                separators,
                "languages",
                languages);
    }

    public AdaptiveOptions single(int size, int overlap, int tokens) {
        return new AdaptiveOptions(
                strategy,
                size,
                Math.min(overlap, size - 1),
                tokens,
                false,
                parentChunkSize,
                Math.min(childChunkSize, parentChunkSize),
                separators,
                languages);
    }
}
