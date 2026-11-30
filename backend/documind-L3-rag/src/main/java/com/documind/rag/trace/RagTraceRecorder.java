package com.documind.rag.trace;

import cn.hutool.core.util.IdUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
@RequiredArgsConstructor
public class RagTraceRecorder {

    private static final int MAX_QUESTION_CHARS = 500;
    private static final int MAX_ERROR_CHARS = 1000;

    private final RagTraceMapper mapper;
    private final ObjectMapper json;

    public TraceSession session(String conversationId, String taskId, String userId, String question) {
        return new TraceSession(conversationId, taskId, userId, question);
    }

    /** 阶段由问答线程顺序记录，取消和超时也可以结束链路。 */
    public final class TraceSession {
        private final String conversationId;
        private final String taskId;
        private final String userId;
        private final Map<String, Object> runExtra;
        private String traceId;
        private String rootNodeId;
        private Timing runStart;
        private Stage activeStage;
        private volatile Long ttftMs;
        private boolean recording;
        private boolean finished;

        private TraceSession(String conversationId, String taskId, String userId, String question) {
            this.conversationId = conversationId;
            this.taskId = taskId;
            this.userId = userId;
            this.runExtra = new LinkedHashMap<>();
            if (question != null) runExtra.put("question", truncate(question, MAX_QUESTION_CHARS));
        }

        public synchronized void start() {
            if (finished) return;
            runStart = Timing.now();
            traceId = IdUtil.getSnowflakeNextIdStr();
            recording = persist("insert run", () -> mapper.insertRun(new RagTraceMapper.RunInsert(
                    traceId, traceId, "rag_chat", "RagChatService.run",
                    conversationId, taskId, userId, "RUNNING", runStart.time(), writeJson(runExtra))));
            if (!recording) return;

            String rootId = IdUtil.getSnowflakeNextIdStr();
            if (persist("insert root", () -> mapper.insertNode(new RagTraceMapper.NodeInsert(
                    rootId, traceId, rootId, null, 0, "ROOT", "RAG Chat Pipeline", "RagChatService", "run",
                    "RUNNING", runStart.time(), null, null, "{}")))) {
                rootNodeId = rootId;
            }
        }

        public synchronized void startStage(String type, String name, String className, String methodName,
                                            Map<String, Object> extra) {
            if (!recording || finished) return;
            String nodeId = IdUtil.getSnowflakeNextIdStr();
            Timing start = Timing.now();
            if (persist("insert " + type, () -> mapper.insertNode(new RagTraceMapper.NodeInsert(
                    nodeId, traceId, nodeId, rootNodeId, 1, type, name, className, methodName,
                    "RUNNING", start.time(), null, null, writeJson(extra))))) {
                activeStage = new Stage(nodeId, start, extra);
            }
        }

        public synchronized void completeStage(Map<String, Object> extra) {
            finishStage("SUCCESS", null, extra, Timing.now());
        }

        public synchronized void failStage(String error) {
            finishStage("FAILED", error, Map.of(), Timing.now());
        }

        private void finishStage(String status, String error, Map<String, Object> extra, Timing end) {
            Stage stage = activeStage;
            if (stage == null) return;
            activeStage = null;
            var merged = new LinkedHashMap<>(stage.extra());
            merged.putAll(extra);
            persist("finish stage", () -> mapper.finishNode(stage.id(), status, error, end.time(),
                    stage.start().elapsedMs(end.nanos()), writeJson(merged)));
        }

        /** 由持有 SSE 输出锁的线程调用。 */
        public void markFirstToken() {
            if (recording && ttftMs == null) {
                ttftMs = runStart.elapsedMs(System.nanoTime());
            }
        }

        public synchronized void finish(String taskStatus, String error, int answerChars) {
            if (finished) return;
            finished = true;
            if (!recording) return;

            Long firstTokenMs = ttftMs;
            Timing end = Timing.now();
            String status = "SUCCESS".equals(taskStatus) ? "SUCCESS" : "FAILED";
            String message = "SUCCESS".equals(status) ? null : truncate(error, MAX_ERROR_CHARS);
            if ("CANCELLED".equals(taskStatus) && message == null) message = "任务已取消";
            finishStage("FAILED", message, Map.of(), end);

            long duration = runStart.elapsedMs(end.nanos());
            String finalMessage = message;
            if (rootNodeId != null) {
                persist("finish root", () -> mapper.finishNode(rootNodeId, status, finalMessage,
                        end.time(), duration, "{}"));
            }

            if (firstTokenMs != null) {
                runExtra.put("ttftMs", firstTokenMs);
                String id = IdUtil.getSnowflakeNextIdStr();
                LocalDateTime reached = runStart.time().plusNanos(TimeUnit.MILLISECONDS.toNanos(firstTokenMs));
                persist("insert first token", () -> mapper.insertNode(new RagTraceMapper.NodeInsert(
                        id, traceId, id, rootNodeId, 1, "USER_TTFT", "首字延迟", "RagChatService", "delta",
                        "SUCCESS", runStart.time(), reached, firstTokenMs, writeJson(Map.of("ttftMs", firstTokenMs)))));
            }

            runExtra.put("answerChars", answerChars);
            persist("finish run", () -> mapper.finishRun(traceId, status, finalMessage,
                    end.time(), duration, writeJson(runExtra)));
        }

        private boolean persist(String action, Runnable write) {
            try {
                write.run();
                return true;
            } catch (RuntimeException failure) {
                log.warn("RAG trace {} {} failed ({})", traceId, action, failure.getClass().getSimpleName());
                return false;
            }
        }
    }

    private record Stage(String id, Timing start, Map<String, Object> extra) { }

    private record Timing(LocalDateTime time, long nanos) {
        static Timing now() {
            return new Timing(LocalDateTime.now(), System.nanoTime());
        }

        long elapsedMs(long endNanos) {
            return TimeUnit.NANOSECONDS.toMillis(endNanos - nanos);
        }
    }

    private String writeJson(Map<String, Object> value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            return "{}";
        }
    }

    private static String truncate(String value, int max) {
        if (value == null || value.length() <= max || value.codePointCount(0, value.length()) <= max) return value;
        return value.substring(0, value.offsetByCodePoints(0, max));
    }
}
