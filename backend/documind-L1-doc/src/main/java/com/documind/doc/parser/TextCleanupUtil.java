package com.documind.doc.parser;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * 文档解析后的文本规范化工具类（严格对齐 Ragent TextCleanupUtil）
 * 依次完成：
 * 1. 剔除 PostgreSQL 严禁的 NUL 空字符 (\u0000)
 * 2. 剥离 UTF-8 BOM 头 (﻿)
 * 3. 清理行尾空白与制表符
 * 4. 将连续 3 个及以上多余空行压缩为标准的双换行 (\n\n)
 * 5. 首尾空白裁剪
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class TextCleanupUtil {

    public static String cleanup(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }

        return text
                // 彻底剔除引起 PG 崩溃的 0x00
                .replace("\u0000", "")
                // 剥离 BOM 头
                .replace("﻿", "")
                // 清除行尾多余的空格与 Tab
                .replaceAll("[ \\t]+\\n", "\n")
                // 将过量的连续空行压成标准的段落换行
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
    }
}
