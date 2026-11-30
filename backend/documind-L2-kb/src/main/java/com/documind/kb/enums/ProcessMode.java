package com.documind.kb.enums;

import cn.hutool.core.util.StrUtil;
import lombok.Getter;

/**
 * 文档处理模式枚举
 */
@Getter
public enum ProcessMode {

    /**
     * 分块策略模式（默认）
     */
    CHUNK("chunk"),

    /**
     * Pipeline 管道模式
     */
    PIPELINE("pipeline");

    private final String value;

    ProcessMode(String value) {
        this.value = value;
    }

    public static ProcessMode fromValue(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim().toLowerCase();
        for (ProcessMode mode : values()) {
            if (mode.value.equals(normalized)) {
                return mode;
            }
        }
        return null;
    }

    public static ProcessMode normalize(String value) {
        if (StrUtil.isBlank(value)) {
            throw new IllegalArgumentException("处理模式不能为空");
        }
        ProcessMode result = fromValue(value);
        if (result == null) {
            throw new IllegalArgumentException("不支持的处理模式: " + value);
        }
        return result;
    }
}
