package com.documind.kb.enums;

import cn.hutool.core.util.StrUtil;
import lombok.Getter;

/**
 * 数据来源类型
 */
@Getter
public enum SourceType {

    FILE("file"),
    URL("url");

    private final String value;

    SourceType(String value) {
        this.value = value;
    }

    public static SourceType fromValue(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim().toLowerCase();
        if ("file".equals(normalized) || "localfile".equals(normalized) || "local_file".equals(normalized)) {
            return FILE;
        }
        if ("url".equals(normalized)) {
            return URL;
        }
        return null;
    }

    public static SourceType normalize(String value) {
        if (StrUtil.isBlank(value)) {
            throw new IllegalArgumentException("value must not be blank");
        }
        SourceType result = fromValue(value);
        if (result == null) {
            throw new IllegalArgumentException("不支持的来源类型: " + value);
        }
        return result;
    }
}
