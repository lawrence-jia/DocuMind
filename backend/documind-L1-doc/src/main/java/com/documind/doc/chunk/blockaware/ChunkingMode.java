package com.documind.doc.chunk.blockaware;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import lombok.Getter;

import java.util.Map;

@Getter
public enum ChunkingMode {
    AUTO("auto", "自动：结构自适应"),
    HEADING("heading", "标题优先"),
    HEURISTIC("heuristic", "版式与章节线索"),
    RECURSIVE("recursive", "递归分隔符");

    private final String value;
    private final String label;
    ChunkingMode(String value, String label) {
        this.value = value;
        this.label = label;
    }

    public Map<String, Object> getDefaultConfig() {
        return createOptions(Map.of()).toConfigMap();
    }

    public AdaptiveOptions createOptions(Map<String, Object> config) {
        return AdaptiveOptions.from(value, config);
    }

    @JsonCreator
    public static ChunkingMode fromValue(String value) {
        if (value == null) return null;
        String normalized = value.trim().toLowerCase().replace('-', '_');
        for (ChunkingMode strategy : values()) {
            if (strategy.value.equalsIgnoreCase(normalized)
                    || strategy.name().equalsIgnoreCase(normalized)) {
                return strategy;
            }
        }
        throw new IllegalArgumentException("Unknown chunk strategy " + value);
    }

    @JsonValue
    public String getValue() {
        return value;
    }
}
