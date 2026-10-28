package com.documind.kb.schedule;

/** 诊断记录不保存 URL 查询凭据或完整远程响应，保留有限长度的错误摘要。 */
public final class KnowledgeLogSanitizer {
    private KnowledgeLogSanitizer() { }
    public static String sanitize(String message) {
        if (message == null) return null;
        String safe = message.replaceAll("(?i)https?://[^\\s]+", "[URL]")
                .replaceAll("(?i)(authorization|token|password|secret|api[_-]?key)[\"']?\\s*[:=]\\s*[\"']?(?:bearer\\s+)?[^\\s,;\"']+", "$1=[REDACTED]");
        return safe.substring(0, Math.min(safe.length(), 1000));
    }
}
