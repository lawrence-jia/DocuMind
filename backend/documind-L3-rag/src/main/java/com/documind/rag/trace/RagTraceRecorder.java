package com.documind.rag.trace;

import com.documind.rag.dao.RagIds;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@Slf4j
@Service
public class RagTraceRecorder {

    private static final int MAX_QUESTION_CHARS = 500;
    private static final int MAX_ERROR_CHARS = 1000;
    private static final long DROP_LOG_INTERVAL_MS = 10_000L;

    private final RagIds ragIds;
    private final RagTraceMapper mapper;
    private final ObjectMapper json;
    private final boolean asyncEnabled;
    private final int batchSize;
    private final long flushIntervalMs;
    private final ArrayBlockingQueue<RagTraceMapper.TraceOp> queue;
    private final Thread flusherThread;
    private final Object flushLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong droppedCount = new AtomicLong();
    private final AtomicLong lastDropLogMs = new AtomicLong();

    /** Synchronous mode constructor kept for backwards compatibility with existing callers/tests. */
    public RagTraceRecorder(RagTraceMapper mapper, ObjectMapper json, RagIds ragIds) {
        this(mapper, json, ragIds, false, 64, 200, 4096);
    }

    @Autowired
    public RagTraceRecorder(
            RagTraceMapper mapper,
            ObjectMapper json,
            RagIds ragIds,
            @Value("${rag.trace.async-enabled:true}") boolean asyncEnabled,
            @Value("${rag.trace.batch-size:64}") int batchSize,
            @Value("${rag.trace.flush-interval-ms:200}") long flushIntervalMs,
            @Value("${rag.trace.queue-capacity:4096}") int queueCapacity) {
        this.ragIds = ragIds;
        this.mapper = mapper;
        this.json = json;
        this.asyncEnabled = asyncEnabled;
        this.batchSize = Math.max(1, batchSize);
        this.flushIntervalMs = Math.max(10L, flushIntervalMs);
        if (asyncEnabled) {
            this.queue = new ArrayBlockingQueue<>(Math.max(this.batchSize, queueCapacity));
            this.flusherThread = new Thread(this::flushLoop, "rag-trace-flusher");
            this.flusherThread.setDaemon(true);
            this.flusherThread.start();
        } else {
            this.queue = null;
            this.flusherThread = null;
        }
    }

    public TraceSession session(String conversationId, String taskId, String userId, String question) {
        return new TraceSession(conversationId, taskId, userId, question);
    }

    /** Drain currently queued trace operations synchronously in strict FIFO order (for tests/shutdown). */
    void flush() {
        if (!asyncEnabled) return;
        synchronized (flushLock) {
            List<RagTraceMapper.TraceOp> batch = new ArrayList<>(batchSize);
            while (queue.drainTo(batch, batchSize) > 0) {
                writeBatch(batch);
                batch.clear();
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        if (!asyncEnabled || !closed.compareAndSet(false, true)) return;
        flusherThread.interrupt();
        try {
            flusherThread.join(2000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        flush();
    }

    private void flushLoop() {
        List<RagTraceMapper.TraceOp> batch = new ArrayList<>(batchSize);
        while (!closed.get() || !queue.isEmpty()) {
            try {
                RagTraceMapper.TraceOp first = queue.poll(flushIntervalMs, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                synchronized (flushLock) {
                    batch.add(first);
                    long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(flushIntervalMs);
                    while (batch.size() < batchSize) {
                        queue.drainTo(batch, batchSize - batch.size());
                        if (batch.size() >= batchSize) break;
                        long remainingNanos = deadlineNanos - System.nanoTime();
                        if (remainingNanos <= 0L) break;
                        RagTraceMapper.TraceOp next = queue.poll(remainingNanos, TimeUnit.NANOSECONDS);
                        if (next == null) break;
                        batch.add(next);
                    }
                    writeBatch(batch);
                    batch.clear();
                }
            } catch (InterruptedException e) {
                if (closed.get()) {
                    break;
                }
            }
        }
        synchronized (flushLock) {
            if (!batch.isEmpty()) {
                writeBatch(batch);
                batch.clear();
            }
            flush();
        }
    }

    private void writeBatch(List<RagTraceMapper.TraceOp> batch) {
        if (batch.isEmpty()) return;
        try {
            mapper.executeBatch(List.copyOf(batch));
        } catch (RuntimeException failure) {
            log.warn("RAG trace batch write failed (size={}, err={}), falling back to single writes",
                    batch.size(), failure.getClass().getSimpleName());
            int failed = 0;
            for (RagTraceMapper.TraceOp op : batch) {
                try {
                    mapper.executeSingle(op);
                } catch (RuntimeException singleFailure) {
                    failed++;
                }
            }
            if (failed > 0) {
                log.warn("RAG trace single-write fallback dropped {}/{} ops", failed, batch.size());
            }
        }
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
            traceId = ragIds.nextId();
            var runInsert = new RagTraceMapper.RunInsert(
                    traceId, traceId, "rag_chat", "RagChatService.run",
                    conversationId, taskId, userId, "RUNNING", runStart.time(), writeJson(runExtra));
            recording = persist("insert run", runInsert, () -> mapper.insertRun(runInsert));
            if (!recording) return;

            String rootId = ragIds.nextId();
            var rootInsert = new RagTraceMapper.NodeInsert(
                    rootId, traceId, rootId, null, 0, "ROOT", "RAG Chat Pipeline", "RagChatService", "run",
                    "RUNNING", runStart.time(), null, null, "{}");
            if (persist("insert root", rootInsert, () -> mapper.insertNode(rootInsert))) {
                rootNodeId = rootId;
            }
        }

        public synchronized void startStage(String type, String name, String className, String methodName,
                                            Map<String, Object> extra) {
            if (!recording || finished) return;
            String nodeId = ragIds.nextId();
            Timing start = Timing.now();
            var nodeInsert = new RagTraceMapper.NodeInsert(
                    nodeId, traceId, nodeId, rootNodeId, 1, type, name, className, methodName,
                    "RUNNING", start.time(), null, null, writeJson(extra));
            if (persist("insert " + type, nodeInsert, () -> mapper.insertNode(nodeInsert))) {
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
            long elapsed = stage.start().elapsedMs(end.nanos());
            String extraJson = writeJson(merged);
            var op = new RagTraceMapper.NodeFinish(stage.id(), status, error, end.time(), elapsed, extraJson);
            persist("finish stage", op, () -> mapper.finishNode(stage.id(), status, error, end.time(), elapsed, extraJson));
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
                var rootFinish = new RagTraceMapper.NodeFinish(rootNodeId, status, finalMessage, end.time(), duration, "{}");
                persist("finish root", rootFinish, () -> mapper.finishNode(rootNodeId, status, finalMessage,
                        end.time(), duration, "{}"));
            }

            if (firstTokenMs != null) {
                runExtra.put("ttftMs", firstTokenMs);
                String id = ragIds.nextId();
                LocalDateTime reached = runStart.time().plusNanos(TimeUnit.MILLISECONDS.toNanos(firstTokenMs));
                var ttftInsert = new RagTraceMapper.NodeInsert(
                        id, traceId, id, rootNodeId, 1, "USER_TTFT", "首字延迟", "RagChatService", "delta",
                        "SUCCESS", runStart.time(), reached, firstTokenMs, writeJson(Map.of("ttftMs", firstTokenMs)));
                persist("insert first token", ttftInsert, () -> mapper.insertNode(ttftInsert));
            }

            runExtra.put("answerChars", answerChars);
            String runExtraJson = writeJson(runExtra);
            var runFinish = new RagTraceMapper.RunFinish(traceId, status, finalMessage, end.time(), duration, runExtraJson);
            persist("finish run", runFinish, () -> mapper.finishRun(traceId, status, finalMessage,
                    end.time(), duration, runExtraJson));
        }

        private boolean persist(String action, RagTraceMapper.TraceOp op, Runnable syncWrite) {
            if (asyncEnabled) {
                if (closed.get() || !queue.offer(op)) {
                    long dropped = droppedCount.incrementAndGet();
                    long now = System.currentTimeMillis();
                    long prev = lastDropLogMs.get();
                    if (now - prev >= DROP_LOG_INTERVAL_MS && lastDropLogMs.compareAndSet(prev, now)) {
                        log.warn("RAG trace queue full/closed, dropping events (totalDropped={}, lastAction={})",
                                dropped, action);
                    }
                    return false;
                }
                return true;
            }
            try {
                syncWrite.run();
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
