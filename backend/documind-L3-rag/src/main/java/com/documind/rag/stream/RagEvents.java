package com.documind.rag.stream;

import com.documind.rag.prompt.RagCitation;
import java.util.List;

/** 先固定前后端协议；后续 SSE 适配器只负责 name/data 编码，不能决定业务成功或失败。 */
public final class RagEvents {
    private RagEvents() { }
    public static final String META = "meta", REPLACED = "replaced", SNAPSHOT = "snapshot", MESSAGE = "message", SOURCES = "sources",
            PROGRESS = "progress", FINISH = "finish", ERROR = "error", CANCEL = "cancel";
    public record Progress(String stage) { }
    public record Meta(String conversationId, String taskId, String messageId) { }
    public record Snapshot(String taskId, String content, long sequence) { }
    public record Delta(String type, String delta, Long sequence) {
        public static Delta response(String text) { return new Delta("response", text, null); }
        public static Delta response(String text, long sequence) { return new Delta("response", text, sequence); }
    }
    public record Sources(List<RagCitation> sources) {
        public Sources { sources = List.copyOf(sources); }
    }
    public record Finish(String conversationId, String taskId, String messageId, String status) { }
    public record Failure(String error) { }
}
