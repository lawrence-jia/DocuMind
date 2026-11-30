package com.documind.rag.trace;

import cn.hutool.core.util.IdUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * RAG 链路追踪记录器。
 *
 * <p>设计原则：追踪是「尽力而为」的旁路能力，任何持久化异常都只记录日志，
 * 绝不向问答主流程抛出，避免影响用户实际使用。
 */
@Service
@Slf4j
public class RagTraceRecorder {

    private static final int MAX_ERROR_CHARS = 1000;
    private static final int MAX_NODE_TYPE_CHARS = 16;
    private static final int MAX_QUESTION_CHARS = 500;

    private final RagTraceMapper mapper;
    private final ObjectMapper json;

    public RagTraceRecorder(RagTraceMapper mapper, ObjectMapper json) {
        this.mapper = mapper;
        this.json = json;
    }

    /**
     * 开启一次链路运行，并立即写入 ROOT 节点。
     *
     * @return 永不返回 null；即使持久化失败也返回可用会话，便于上层无感调用
     */
    public TraceSession startRun(String traceName, String entryMethod, String conversationId,
                                 String taskId, String userId, String question,
                                 Map<String, Object> extra) {
        String traceId = IdUtil.getSnowflakeNextIdStr();
        String runId = IdUtil.getSnowflakeNextIdStr();
        String rootNodeId = IdUtil.getSnowflakeNextIdStr();
        long startMillis = System.currentTimeMillis();
        LocalDateTime startTime = LocalDateTime.now();

        Map<String, Object> runExtra = new LinkedHashMap<>();
        if (question != null) runExtra.put("question", truncate(question, MAX_QUESTION_CHARS));
        if (extra != null) runExtra.putAll(extra);

        TraceSession session = new TraceSession(traceId, runId, rootNodeId, startMillis, startTime, runExtra);

        try {
            mapper.insertRun(new RagTraceMapper.RunInsert(runId, traceId,
                    truncate(traceName, 128), truncate(entryMethod, 256),
                    conversationId, taskId, userId, "RUNNING", startTime, writeJson(runExtra)));
        } catch (RuntimeException failure) {
            log.warn("RAG trace {} run could not be persisted ({})", traceId, failure.getClass().getSimpleName());
        }

        try {
            mapper.insertNode(new RagTraceMapper.NodeInsert(rootNodeId, traceId,
                    rootNodeId, null, 0, "ROOT", "RAG Chat Pipeline", "RagChatService", "run",
                    "RUNNING", startTime, null, null, writeJson(Map.of())));
        } catch (RuntimeException failure) {
            log.warn("RAG trace {} root node could not be persisted ({})", traceId, failure.getClass().getSimpleName());
        }

        return session;
    }

    public final class TraceSession {
        private final String traceId;
        private final String runId;
        private final String rootNodeId;
        private final long startMillis;
        private final LocalDateTime startTime;
        private final Map<String, Object> runExtra;
        private final Map<String, Long> nodeStarts = new ConcurrentHashMap<>();
        private final Map<String, Map<String, Object>> nodeExtras = new ConcurrentHashMap<>();
        private final AtomicBoolean finished = new AtomicBoolean();
        private volatile Long ttftMs;

        private TraceSession(String traceId, String runId, String rootNodeId, long startMillis,
                             LocalDateTime startTime, Map<String, Object> runExtra) {
            this.traceId = traceId;
            this.runId = runId;
            this.rootNodeId = rootNodeId;
            this.startMillis = startMillis;
            this.startTime = startTime;
            this.runExtra = runExtra;
            nodeStarts.put(rootNodeId, startMillis);
            nodeExtras.put(rootNodeId, new LinkedHashMap<>());
        }

        public String traceId() {
            return traceId;
        }

        public String rootNodeId() {
            return rootNodeId;
        }

        public boolean isFinished() {
            return finished.get();
        }

        /**
         * 记录一个阶段节点开始。
         *
         * @return 节点 ID；追踪不可用时也返回 ID，便于后续 finishNode 调用
         */
        public String startNode(String parentNodeId, int depth, String nodeType, String nodeName,
                                String className, String methodName, Map<String, Object> extra) {
            String nodeId = IdUtil.getSnowflakeNextIdStr();
            long now = System.currentTimeMillis();
            Map<String, Object> nodeExtra = new LinkedHashMap<>();
            if (extra != null) nodeExtra.putAll(extra);
            nodeStarts.put(nodeId, now);
            nodeExtras.put(nodeId, nodeExtra);
            try {
                // 主键与 node_id 保持一致，finishNode 才能按同一标识回写。
                mapper.insertNode(new RagTraceMapper.NodeInsert(nodeId, traceId,
                        nodeId, parentNodeId == null ? rootNodeId : parentNodeId, depth,
                        truncate(nodeType, MAX_NODE_TYPE_CHARS), truncate(nodeName, 128),
                        truncate(className, 256), truncate(methodName, 128), "RUNNING",
                        LocalDateTime.now(), null, null, writeJson(nodeExtra)));
            } catch (RuntimeException failure) {
                log.debug("RAG trace {} node {} could not be persisted ({})", traceId, nodeType,
                        failure.getClass().getSimpleName());
            }
            return nodeId;
        }

        public void finishNode(String nodeId, String status, String errorMessage, Map<String, Object> extra) {
            if (nodeId == null) return;
            Long started = nodeStarts.remove(nodeId);
            Map<String, Object> merged = new LinkedHashMap<>();
            Map<String, Object> startExtra = nodeExtras.remove(nodeId);
            if (startExtra != null) merged.putAll(startExtra);
            if (extra != null) merged.putAll(extra);
            long endMillis = System.currentTimeMillis();
            Long duration = started == null ? null : Math.max(0L, endMillis - started);
            try {
                mapper.finishNode(nodeId, normalizeStatus(status), truncate(errorMessage, MAX_ERROR_CHARS),
                        LocalDateTime.now(), duration, writeJson(merged));
            } catch (RuntimeException failure) {
                log.debug("RAG trace {} node {} could not be finished ({})", traceId, nodeId,
                        failure.getClass().getSimpleName());
            }
        }

        /** 记录首个正文 Token 的到达时间（相对链路开始），仅首次生效。 */
        public void markFirstToken() {
            if (ttftMs != null) return;
            synchronized (this) {
                if (ttftMs == null) ttftMs = Math.max(0L, System.currentTimeMillis() - startMillis);
            }
        }

        /** 结束链路；重复调用幂等。 */
        public void finish(String status, String errorMessage, Map<String, Object> extra) {
            if (!finished.compareAndSet(false, true)) return;
            String finalStatus = normalizeStatus(status);
            String finalError = truncate(errorMessage, MAX_ERROR_CHARS);

            // ROOT 节点与本次运行同生命周期。
            finishNode(rootNodeId, finalStatus, finalError, null);

            Long ttft = ttftMs;
            if (ttft != null) {
                // 首字延迟作为独立里程碑节点，写入失败不影响主流程。
                try {
                    LocalDateTime reached = startTime.plusNanos(ttft * 1_000_000L);
                    String ttftNodeId = IdUtil.getSnowflakeNextIdStr();
                    mapper.insertNode(new RagTraceMapper.NodeInsert(ttftNodeId, traceId,
                            ttftNodeId, rootNodeId, 1, "USER_TTFT", "首字延迟",
                            "RagChatService", "delta", "SUCCESS", startTime, reached, ttft,
                            writeJson(Map.of("ttftMs", ttft))));
                } catch (RuntimeException failure) {
                    log.debug("RAG trace {} ttft milestone could not be persisted ({})", traceId,
                            failure.getClass().getSimpleName());
                }
            }

            Map<String, Object> merged = new LinkedHashMap<>(runExtra);
            if (ttft != null) merged.put("ttftMs", ttft);
            if (extra != null) merged.putAll(extra);

            long duration = Math.max(0L, System.currentTimeMillis() - startMillis);
            try {
                mapper.finishRun(runId, finalStatus, finalError, LocalDateTime.now(), duration, writeJson(merged));
            } catch (RuntimeException failure) {
                log.debug("RAG trace {} run could not be finished ({})", traceId,
                        failure.getClass().getSimpleName());
            }
        }
    }

    private static String normalizeStatus(String status) {
        return "SUCCESS".equalsIgnoreCase(status) ? "SUCCESS" : "FAILED";
    }

    private String writeJson(Map<String, Object> value) {
        try {
            return json.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception failure) {
            return "{}";
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) return null;
        int points = value.codePointCount(0, value.length());
        if (points <= max) return value;
        return value.substring(0, value.offsetByCodePoints(0, max));
    }
}
