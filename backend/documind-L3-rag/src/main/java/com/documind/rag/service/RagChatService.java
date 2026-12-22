package com.documind.rag.service;

import com.documind.foundation.exceptions.ClientException;
import com.documind.rag.attachment.AttachmentEvidence;
import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.config.RagExecutionConfiguration;
import com.documind.rag.controller.dto.RagChatRequest;
import com.documind.rag.history.RagHistoryStore;
import com.documind.rag.prompt.*;
import com.documind.rag.retrieval.RetrievalPipeline;
import com.documind.repository.rerank.ResourceLimiter;
import com.documind.rag.stream.RagEvents;
import com.documind.rag.trace.RagTraceRecorder;
import com.documind.rag.retrieval.RetrievalDiagnostics;
import com.documind.repository.chat.*;
import com.documind.repository.embedding.config.AiModelProperties;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

@Service
@Slf4j
public class RagChatService {
    private final AgentChat agent;
    private final ChatTaskCluster cluster;
    private final RetrievalPipeline pipeline;
    private final ResourceLimiter limits;
    private final ChatTaskService tasks;
    private final RagPromptBuilder prompts;
    private final ChatAttachmentService attachments;
    private final RagHistoryStore history;
    private final ChatClient client;
    private final AiModelProperties models;
    private final RagChatProperties properties;
    private final Executor executor;
    private final Executor sseExecutor;
    private final ScheduledExecutorService deadlines;
    private final Semaphore slots;
    private final ConcurrentMap<String, Running> running = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object lifecycle = new Object();

    private final RagTraceRecorder traceRecorder;
    private final ConversationSummaryDispatcher summaryDispatcher;
    private final JevQuickAnswerService quickAnswers;
    private final GroundingService grounding;

    /** Spring entry point. Both the optional Keel Agent and JEV quick-answer path are injected here. */
    @Autowired
    public RagChatService(ChatTaskService tasks, RetrievalPipeline pipeline, RagPromptBuilder prompts,
                          RagHistoryStore history, ChatClient client, AiModelProperties models, RagChatProperties properties,
                          @Qualifier("ragChatExecutor") Executor executor,
                          @Qualifier("ragSseExecutor") Executor sseExecutor,
                          @Qualifier("ragChatDeadlines") ScheduledExecutorService deadlines,
                          ChatAttachmentService attachments, RagTraceRecorder traceRecorder,
                          ConversationSummaryDispatcher summaryDispatcher, ResourceLimiter limits,
                          Optional<ChatTaskCluster> cluster, Optional<AgentChat> agent,
                          JevQuickAnswerService quickAnswers, GroundingService grounding) {
        this.agent = agent.orElse(null);
        this.cluster = cluster.orElse(null);
        this.tasks = tasks;
        this.pipeline = pipeline;
        this.limits = limits;
        this.prompts = prompts;
        this.attachments = attachments;
        this.traceRecorder = traceRecorder;
        this.summaryDispatcher = summaryDispatcher;
        this.quickAnswers = quickAnswers;
        this.grounding = grounding;
        this.history = history;
        this.client = client;
        this.models = models;
        this.properties = properties;
        this.executor = executor;
        this.sseExecutor = sseExecutor == null ? Runnable::run : sseExecutor;
        this.deadlines = deadlines;
        slots = new Semaphore(properties.getMaxConcurrentTasks() + properties.getMaxQueuedTasks());
    }

    /** Compatibility constructor for tests wiring an optional Agent without JevQuickAnswerService. */
    public RagChatService(ChatTaskService tasks, RetrievalPipeline pipeline, RagPromptBuilder prompts,
                          RagHistoryStore history, ChatClient client, AiModelProperties models, RagChatProperties properties,
                          Executor executor, Executor sseExecutor, ScheduledExecutorService deadlines,
                          ChatAttachmentService attachments, RagTraceRecorder traceRecorder,
                          ConversationSummaryDispatcher summaryDispatcher, ResourceLimiter limits,
                          Optional<ChatTaskCluster> cluster, Optional<AgentChat> agent) {
        this(tasks, pipeline, prompts, history, client, models, properties, executor, sseExecutor, deadlines,
                attachments, traceRecorder, summaryDispatcher, limits, cluster, agent, null, null);
    }

    /** Compatibility constructor for focused tests without Agent or JEV quick-answer path. */
    public RagChatService(ChatTaskService tasks, RetrievalPipeline pipeline, RagPromptBuilder prompts,
                          RagHistoryStore history, ChatClient client, AiModelProperties models, RagChatProperties properties,
                          Executor executor, Executor sseExecutor, ScheduledExecutorService deadlines,
                          ChatAttachmentService attachments, RagTraceRecorder traceRecorder,
                          ConversationSummaryDispatcher summaryDispatcher, ResourceLimiter limits,
                          Optional<ChatTaskCluster> cluster) {
        this(tasks, pipeline, prompts, history, client, models, properties, executor, sseExecutor, deadlines,
                attachments, traceRecorder, summaryDispatcher, limits, cluster, Optional.empty(), null, null);
    }

    public boolean agentEnabled() { return agent != null; }

    public Start start(String userId, RagChatRequest request) {
        if (request.agent()) {
            if (!agentEnabled()) {
                var existing = tasks.existing(userId, request);
                if (existing != null) return new Start(existing, null);
                throw new ClientException("智能推理未接入，请切换至快速问答");
            }
            if (request.kbIds().isEmpty() || Boolean.TRUE.equals(request.directChat()))
                throw new ClientException("智能推理需要选择知识库");
        }
        if (closed.get()) throw new ClientException("服务正在关闭，请稍后重试");
        if (!slots.tryAcquire()) {
            var existing = tasks.existing(userId, request);
            if (existing != null) return new Start(existing, null);
            throw new Busy();
        }
        ChatTaskService.Registration registration = null;
        Running task = null;
        try {
            registration = tasks.begin(userId, request);
            if (!registration.created()) return new Start(registration, null);
            var state = tasks.state(userId, registration.taskId());
            task = new Running(userId, request, registration, state.deadlineMillis());
            synchronized (lifecycle) {
                if (closed.get()) throw new ClientException("服务正在关闭，请稍后重试");
                running.put(registration.taskId(), task);
            }
            task.initialize();
            try {
                task.submit();
            } catch (RejectedExecutionException busy) {
                task.requestEnd(new Ending("FAILED", ChatTaskService.Failure.GENERATION_FAILED, "问答执行队列已满，请稍后重试"));
            }
            return new Start(registration, task.initialEmitter);
        } catch (RuntimeException failure) {
            if (task != null) {
                task.requestEnd(new Ending("FAILED", ChatTaskService.Failure.GENERATION_FAILED, "问答任务启动失败"));
                return new Start(registration, task.initialEmitter);
            }
            if (registration != null && registration.created()) {
                try { tasks.fail(userId, registration.taskId(), null, List.of(), ChatTaskService.Failure.GENERATION_FAILED); }
                catch (RuntimeException ignored) { log.warn("RAG task {} could not be finalized during admission", registration.taskId()); }
            }
            throw failure;
        } finally {
            if (task == null) slots.release();
        }
    }

    public SseEmitter resume(String userId, String taskId) {
        var snapshot = tasks.snapshot(userId, taskId);
        if (!"RUNNING".equals(snapshot.status())) return replaySnapshot(snapshot);
        if (cluster != null) {
            var state = tasks.state(userId, taskId);
            long timeout = Math.max(1L, state.deadlineMillis() - System.currentTimeMillis()) + 5000L;
            return cluster.follow(userId, snapshot, timeout);
        }
        var task = running.get(taskId);
        if (task != null && task.userId.equals(userId)) {
            long remaining = Math.max(1L, task.deadlineMillis - System.currentTimeMillis()) + 5000L;
            var emitter = new SseEmitter(remaining);
            var sub = task.newSubscriber(emitter, true);
            if (task.attachSubscriber(sub)) {
                return emitter;
            }
        }
        return replaySnapshot(tasks.snapshot(userId, taskId));
    }

    private SseEmitter replaySnapshot(ChatTaskService.SnapshotView snap) {
        var emitter = new SseEmitter(10_000L);
        sendTerminal(emitter, snap, true);
        return emitter;
    }

    static void sendTerminal(SseEmitter emitter, ChatTaskService.SnapshotView snap, boolean meta) {
        try {
            if (meta) emitter.send(SseEmitter.event().name(RagEvents.META)
                    .data(new RagEvents.Meta(snap.conversationId(), snap.taskId(), snap.messageId())));
            String status = snap.status();
            String content = snap.content() == null ? "" : snap.content();
            List<RagCitation> src = snap.sources() == null ? List.of() : snap.sources();
            if ("SUCCESS".equals(status)) {
                emitter.send(SseEmitter.event().name(RagEvents.SNAPSHOT)
                        .data(new RagEvents.Snapshot(snap.taskId(), content, 1L)));
                emitter.send(SseEmitter.event().name(RagEvents.SOURCES).data(new RagEvents.Sources(src)));
                emitter.send(SseEmitter.event().name(RagEvents.FINISH)
                        .data(new RagEvents.Finish(snap.conversationId(), snap.taskId(), snap.messageId(), "SUCCESS")));
            } else if ("CANCELLED".equals(status)) {
                if (!content.isEmpty()) {
                    emitter.send(SseEmitter.event().name(RagEvents.SNAPSHOT)
                            .data(new RagEvents.Snapshot(snap.taskId(), content, 1L)));
                }
                emitter.send(SseEmitter.event().name(RagEvents.SOURCES).data(new RagEvents.Sources(src)));
                emitter.send(SseEmitter.event().name(RagEvents.CANCEL)
                        .data(new RagEvents.Finish(snap.conversationId(), snap.taskId(), snap.messageId(), "CANCELLED")));
            } else if ("RUNNING".equals(status)) {
                emitter.send(SseEmitter.event().name(RagEvents.ERROR)
                        .data(new RagEvents.Failure("后台生成任务已中断，请重新提问")));
            } else {
                if (!content.isEmpty()) {
                    emitter.send(SseEmitter.event().name(RagEvents.SNAPSHOT)
                            .data(new RagEvents.Snapshot(snap.taskId(), content, 1L)));
                }
                String msg = snap.errorMessage() == null || snap.errorMessage().isBlank()
                        ? "本轮问答已失败，请重试" : snap.errorMessage();
                emitter.send(SseEmitter.event().name(RagEvents.ERROR).data(new RagEvents.Failure(msg)));
            }
        } catch (IOException | IllegalStateException ignored) {
            // Client already disconnected while replaying snapshot.
        } finally {
            emitter.complete();
        }
    }

    public void stop(String userId, String taskId) {
        var state = tasks.state(userId, taskId);
        if (!"RUNNING".equals(state.status())) return;
        var task = running.get(taskId);
        if (task != null && task.userId.equals(userId)) {
            task.requestEnd(new Ending("CANCELLED", null, null));
        } else if (cluster != null) {
            cluster.stop(userId, taskId);
        } else {
            tasks.cancel(userId, taskId, null, List.of());
        }
    }

    public void cancelConversation(String userId, String conversationId) {
        for (var task : running.values())
            if (task.userId.equals(userId) && task.registration.conversationId().equals(conversationId))
                task.requestEnd(new Ending("CANCELLED", null, null));
    }

    @PreDestroy
    public void close() {
        List<Running> snapshot;
        synchronized (lifecycle) {
            closed.set(true);
            snapshot = List.copyOf(running.values());
        }
        for (var task : snapshot)
            task.requestEnd(new Ending("FAILED", ChatTaskService.Failure.GENERATION_FAILED, "服务正在关闭，本轮生成已结束"));
    }

    public static final class Busy extends ClientException {
        public Busy() { super("问答服务繁忙，请稍后重试"); }
    }

    public record Start(ChatTaskService.Registration registration, SseEmitter emitter) { }
    private record Ending(String status, ChatTaskService.Failure failure, String error) { }

    private static final class Subscriber {
        final SseEmitter emitter;
        final boolean needsSnapshot;
        final AtomicBoolean closed = new AtomicBoolean();
        boolean scheduled; // guarded by stateLock
        boolean heartbeatPending;
        boolean metaSent;
        boolean snapshotSent;
        int sentOffset;
        String sentStage;

        Subscriber(SseEmitter emitter, boolean needsSnapshot) {
            this.emitter = emitter;
            this.needsSnapshot = needsSnapshot;
        }
    }

    private final class Running implements ChatTaskCluster.Owner {
        private long published = -1;
        private String publishedStage;
        private boolean remote;
        final String userId;
        final RagChatRequest request;
        final ChatTaskService.Registration registration;
        final SseEmitter initialEmitter;
        final long deadlineMillis;
        final AtomicBoolean ended = new AtomicBoolean();
        final AtomicReference<Ending> requested = new AtomicReference<>();
        volatile AgentChat.Call agentCall;
        final AtomicReference<ChatClient.Call> modelCall = new AtomicReference<>();
        final Object stateLock = new Object();
        final StringBuilder answer = new StringBuilder();
        final AtomicReference<Subscriber> activeSubscriber = new AtomicReference<>();
        final Object workLock = new Object();
        final Runnable work = this::runWork;
        final AtomicBoolean slotReleased = new AtomicBoolean();
        int workState;
        volatile List<RagCitation> sources = List.of();
        volatile ScheduledFuture<?> deadline;
        volatile ScheduledFuture<?> heartbeat;
        volatile ScheduledFuture<?> graceFuture;
        long disconnectGen;
        long sequence;
        String currentStage;
        boolean terminalReady;
        String terminalStatus;
        String terminalError;
        List<RagCitation> terminalSources = List.of();
        final RagTraceRecorder.TraceSession trace;
        String phase = "retrieval";
        int answerChars;

        Running(String userId, RagChatRequest request, ChatTaskService.Registration registration, long deadlineMillis) {
            this.userId = userId;
            this.request = request;
            this.registration = registration;
            this.deadlineMillis = deadlineMillis;
            trace = traceRecorder.session(registration.conversationId(), registration.taskId(), userId, request.question());
            initialEmitter = new SseEmitter(Math.max(1L, deadlineMillis - System.currentTimeMillis()) + 5000L);
            activeSubscriber.set(newSubscriber(initialEmitter, false));
        }

        Subscriber newSubscriber(SseEmitter emitter, boolean needsSnapshot) {
            Subscriber sub = new Subscriber(emitter, needsSnapshot);
            emitter.onCompletion(() -> detachSubscriber(sub, false));
            emitter.onError(error -> detachSubscriber(sub, false));
            emitter.onTimeout(() -> detachSubscriber(sub, false));
            return sub;
        }

        void submit() {
            synchronized (workLock) {
                if (workState == 0) executor.execute(work);
            }
        }

        void runWork() {
            synchronized (workLock) {
                if (workState != 0) return;
                workState = 1;
            }
            try {
                if (ended.get()) return;
                trace.start();
                execute();
            } finally {
                synchronized (workLock) { workState = 2; }
                releaseSlot();
            }
        }

        void discardQueuedWork() {
            synchronized (workLock) {
                if (workState != 0) return;
                workState = 2;
                if (executor instanceof ThreadPoolTaskExecutor spring) RagExecutionConfiguration.removeQueuedTask(spring, work);
                else if (executor instanceof ThreadPoolExecutor pool) pool.remove(work);
            }
            releaseSlot();
        }

        void releaseSlot() {
            if (slotReleased.compareAndSet(false, true)) slots.release();
        }

        @Override
        public void sync() {
            String text, stage;
            long version;
            synchronized (stateLock) {
                if (ended.get()) return;
                version = sequence;
                stage = currentStage;
                text = version == published && Objects.equals(stage, publishedStage) ? null : answer.toString();
            }
            var state = cluster.publish(registration.taskId(), version, text, stage);
            if (ended.get()) return;
            published = version;
            publishedStage = stage;
            switch (state) {
                case "stop" -> requestEnd(new Ending("CANCELLED", null, null));
                case "lost" -> lost();
                case "watching" -> {
                    if (!remote) {
                        remote = true;
                        attachSubscriber(null); // the Redis subscriber supersedes the local SSE writer
                    }
                }
                case "away" -> {
                    if (remote) {
                        remote = false;
                        detachSubscriber(null, false);
                    }
                }
            }
        }

        @Override
        public void lost() {
            if (ended.get()) return;
            var state = tasks.state(userId, registration.taskId());
            requestEnd("CANCELLED".equals(state.status()) ? new Ending("CANCELLED", null, null)
                    : new Ending("FAILED", ChatTaskService.Failure.OWNER_LOST, "执行节点租约失效"));
        }

        void initialize() {
            if (ended.get()) return;
            if (cluster != null) cluster.open(registration.taskId(), this);
            if (ended.get()) {
                if (cluster != null) cluster.finish(registration.taskId(), this);
                return;
            }
            scheduleFlush();
            var timeout = deadlines.schedule(() -> CompletableFuture.runAsync(() ->
                    requestEnd(new Ending("FAILED", ChatTaskService.Failure.TIMEOUT, "问答超时，请稍后重试"))),
                    Math.max(0L, deadlineMillis - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
            deadline = timeout;
            if (ended.get()) { timeout.cancel(false); return; }
            var keepalive = deadlines.scheduleWithFixedDelay(this::heartbeat, 10, 10, TimeUnit.SECONDS);
            heartbeat = keepalive;
            if (ended.get()) keepalive.cancel(false);
        }

        boolean attachSubscriber(Subscriber next) {
            Subscriber previous;
            ScheduledFuture<?> oldGrace;
            synchronized (stateLock) {
                if (terminalReady) {
                    return false;
                }
                previous = activeSubscriber.getAndSet(next);
                disconnectGen++;
                oldGrace = graceFuture;
                graceFuture = null;
            }
            if (oldGrace != null) oldGrace.cancel(false);
            scheduleFlush();
            if (previous != null && previous != next) scheduleFlush(previous);
            return true;
        }

        void detachSubscriber(Subscriber sub, boolean completeEmitter) {
            if (sub != null) sub.closed.set(true);
            if (completeEmitter && sub != null) {
                try { sub.emitter.complete(); } catch (IllegalStateException ignored) {}
            }
            long expectedGen;
            ScheduledFuture<?> oldGrace;
            boolean scheduleGrace = false;
            synchronized (stateLock) {
                if (activeSubscriber.get() != sub) return;
                activeSubscriber.set(null);
                expectedGen = ++disconnectGen;
                oldGrace = graceFuture;
                graceFuture = null;
                if (!ended.get() && requested.get() == null) {
                    scheduleGrace = true;
                }
            }
            if (oldGrace != null) oldGrace.cancel(false);
            if (scheduleGrace) {
                long graceSeconds = Math.max(1L, properties.getDisconnectGraceSeconds());
                ScheduledFuture<?> future = deadlines.schedule(() -> onGraceExpired(expectedGen),
                        graceSeconds, TimeUnit.SECONDS);
                boolean cancelImmediately;
                synchronized (stateLock) {
                    if (disconnectGen == expectedGen && activeSubscriber.get() == null && !ended.get()) {
                        graceFuture = future;
                        cancelImmediately = false;
                    } else {
                        cancelImmediately = true;
                    }
                }
                if (cancelImmediately) future.cancel(false);
            }
        }

        private void onGraceExpired(long expectedGen) {
            var failure = new Ending("FAILED", ChatTaskService.Failure.DISCONNECTED, "客户端连接已断开");
            synchronized (stateLock) {
                if (ended.get() || activeSubscriber.get() != null || disconnectGen != expectedGen) return;
                // Claim cancellation before releasing the lock. A resumed connection wins if it attached first.
                if (!requested.compareAndSet(null, failure)) return;
                graceFuture = null;
            }
            CompletableFuture.runAsync(() -> requestEnd(failure));
        }

        void scheduleFlush() {
            scheduleFlush(activeSubscriber.get());
        }

        private void scheduleFlush(Subscriber sub) {
            synchronized (stateLock) {
                if (sub == null || sub.closed.get() || sub.scheduled) return;
                sub.scheduled = true;
            }
            try {
                sseExecutor.execute(() -> drainSubscriber(sub));
            } catch (RejectedExecutionException full) {
                detachSubscriber(sub, true);
            }
        }

        // One writer per subscriber. Decide what to send and advance its cursor atomically;
        // never perform socket I/O under stateLock or on the deadline scheduler.
        private void drainSubscriber(Subscriber sub) {
            try {
                while (!sub.closed.get()) {
                    SseEmitter.SseEventBuilder event;
                    SseEmitter.SseEventBuilder sourcesEvent = null;
                    boolean last = false;
                    synchronized (stateLock) {
                        if (activeSubscriber.get() != sub) {
                            event = SseEmitter.event().name(RagEvents.REPLACED).data(Map.of("taskId", registration.taskId()));
                            last = true;
                        } else if (!sub.metaSent) {
                            event = SseEmitter.event().name(RagEvents.META).data(new RagEvents.Meta(
                                    registration.conversationId(), registration.taskId(), registration.messageId()));
                            sub.metaSent = true;
                        } else if (sub.needsSnapshot && !sub.snapshotSent) {
                            event = SseEmitter.event().name(RagEvents.SNAPSHOT)
                                    .data(new RagEvents.Snapshot(registration.taskId(), answer.toString(), sequence));
                            sub.sentOffset = answer.length();
                            sub.snapshotSent = true;
                        } else if (!terminalReady && currentStage != null && !currentStage.equals(sub.sentStage)) {
                            event = SseEmitter.event().name(RagEvents.PROGRESS).data(new RagEvents.Progress(currentStage));
                            sub.sentStage = currentStage;
                        } else if (answer.length() > sub.sentOffset) {
                            event = SseEmitter.event().name(RagEvents.MESSAGE)
                                    .data(RagEvents.Delta.response(answer.substring(sub.sentOffset), sequence));
                            sub.sentOffset = answer.length();
                        } else if (terminalReady) {
                            last = true;
                            if ("SUCCESS".equals(terminalStatus) || "CANCELLED".equals(terminalStatus)) {
                                String name = "SUCCESS".equals(terminalStatus) ? RagEvents.FINISH : RagEvents.CANCEL;
                                sourcesEvent = SseEmitter.event().name(RagEvents.SOURCES).data(new RagEvents.Sources(terminalSources));
                                event = SseEmitter.event().name(name).data(completion(terminalStatus));
                            } else {
                                event = SseEmitter.event().name(RagEvents.ERROR).data(new RagEvents.Failure(
                                        terminalError == null ? "本轮问答已失败，请重试" : terminalError));
                            }
                        } else if (sub.heartbeatPending) {
                            sub.heartbeatPending = false;
                            event = SseEmitter.event().comment("keepalive");
                        } else {
                            sub.scheduled = false;
                            return;
                        }
                    }
                    if (sourcesEvent != null) sub.emitter.send(sourcesEvent);
                    sub.emitter.send(event);
                    if (last) {
                        sub.closed.set(true);
                        activeSubscriber.compareAndSet(sub, null);
                        sub.emitter.complete();
                        return;
                    }
                }
            } catch (IOException | IllegalStateException failure) {
                detachSubscriber(sub, true);
            }
        }

        // ==================== RAG 问答执行主流程 ====================
        void execute() {
            if (ended.get()) return;
            try {
                if (request.agent()) {
                    answerWithAgent();
                    return;
                }
                // 【业务节点 1: 会话历史加载与多轮摘要压缩】
                // 读取近期对话历史，若超出 Token 预算则异步/增量触发摘要压缩
                phase = "history";
                trace.startStage("HISTORY", "会话历史加载", "RagHistoryStore", "load", Map.of());
                var context = history.load(userId, registration.conversationId(), registration.taskId(), Math.max(1, properties.getHistoryKeepTurns()));
                boolean summaryScheduled = summaryDispatcher.dispatch(userId, registration.conversationId(), registration.taskId(), context);
                if (ended.get() || requested.get() != null) return;
                var historyMessages = historyMessages(context.turns());
                String summary = context.summary() == null ? null : context.summary().content();
                trace.completeStage(Map.of("turns", context.turns().size(), "summarized", summary != null, "summaryScheduled", summaryScheduled));
                String question = request.question();
                var attachmentContext=attachments.context(userId,registration.conversationId(),registration.userMessageId());
                if (request.kbIds().isEmpty()) {
                    if (attachmentContext.present()) {
                        answerAttachments(attachmentContext, summary, historyMessages);
                    } else if (Boolean.TRUE.equals(request.directChat())) {
                        answerDirect("你是 DocuMind 助手。根据对话回答用户，明确表达不确定性。不要声称检索过知识库，也不要生成来源编号。",
                                summary, historyMessages);
                    } else {
                        requestEnd(new Ending("FAILED", ChatTaskService.Failure.GENERATION_FAILED,
                                "本轮附件没有可分析的内容，请重新上传"));
                    }
                    return;
                }

                var rewriteHistory = new ArrayList<ChatMessage>();
                if (summary != null && !summary.isBlank()) rewriteHistory.add(new ChatMessage(ChatMessage.Role.USER, "对话摘要：" + prefix(summary, properties.getMaxSummaryChars())));
                rewriteHistory.addAll(historyMessages);

                phase = "rewrite";
                progress("understand");
                trace.startStage("REWRITE", "术语归一化与查询改写", "RetrievalPipeline", "plan", Map.of("question", question));
                var control = new RetrievalPipeline.Control(() -> ended.get() || requested.get() != null
                        || System.currentTimeMillis() >= deadlineMillis, modelCall);
                var plan = pipeline.plan(question, rewriteHistory, attachmentContext.present(), control);
                control.check();
                var intent = plan.intent();
                trace.completeStage(Map.of("intent", intent.name(), "queries", plan.queries(),
                        "retrievalSkipped", intent != QueryRewriteService.QueryIntent.KB_SEARCH));
                switch (intent) {
                    case CHITCHAT -> {
                        answerDirect("你是 DocuMind 助手。自然、简洁地回应用户的打招呼或日常对话。不要声称检索过知识库，也不要编造来源编号。",
                                summary, historyMessages);
                        return;
                    }
                    case SUMMARIZE -> {
                        answerDirect("你是 DocuMind 助手。仅根据已有对话历史和背景摘要完成用户的总结、提炼、翻译或改写请求；不要编造未在对话中出现的事实，不要声称重新检索了知识库，也不要伪造来源编号。",
                                summary, historyMessages);
                        return;
                    }
                    case ATTACHMENT_ONLY -> {
                        answerAttachments(attachmentContext, summary, historyMessages);
                        return;
                    }
                    case KB_SEARCH -> { }
                }

                // Reserve the same text in the prompt and review. Direct attachment chat is unchanged.
                if (!attachmentContext.imageRefs().isEmpty() && grounding != null && grounding.canReview()) {
                    phase = "model";
                    progress("vision");
                    trace.startStage("LLM_PROVIDER", "提取图片证据", "AttachmentEvidence", "prepare",
                            Map.of("mode", "vision", "images", attachmentContext.imageRefs().size()));
                    attachmentContext = new AttachmentEvidence(attachments, client, limits)
                            .prepare(attachmentContext, modelCall, control::check);
                    control.check();
                    trace.completeStage(Map.of("prepared", true));
                }
                phase = "retrieval";
                progress("retrieve");
                trace.startStage("RETRIEVAL", "混合检索与证据判定", "RetrievalPipeline", "search", Map.of("kbIds", request.kbIds()));
                var diagnostic = RetrievalDiagnostics.online(properties.isRetrievalDiagnosticsEnabled());
                var result = pipeline.search(plan, request.kbIds(), new RetrievalPipeline.Options(null, null, 0, null, attachmentContext.text()),
                        diagnostic, control);
                control.check();
                trace.completeStage(Map.of("evidenceCount", result.snapshot().passages().size(), "evidenceStatus", result.quality().name(),
                        "followUp", result.followUp(), "stages", diagnostic.stages(), "positions", diagnostic.positions(),
                        "rounds", diagnostic.rounds(), "stopReason", diagnostic.stopReason()));
                if (result.snapshot().passages().isEmpty()) {
                    if (attachmentContext.present()) {
                        answerAttachments(attachmentContext, summary, historyMessages);
                        return;
                    }
                    finishWithoutEvidence(GroundingService.emptyResult(result, diagnostic), false);
                    return;
                }
                if ("SOURCE_CHANGED".equals(diagnostic.stopReason()) || "RECALL_UNAVAILABLE".equals(diagnostic.stopReason())) {
                    finishWithoutEvidence(EvidenceState.UNVERIFIED, attachmentContext.present());
                    return;
                }

                if ("JEV_UNAVAILABLE".equals(diagnostic.stopReason())) {
                    showRetrievedText(result.snapshot(), control, attachmentContext.present());
                    return;
                }
                phase = "prompt";
                trace.startStage("PROMPT", "上下文构建", "RagPromptBuilder",
                        "build", Map.of("evidenceCount", result.snapshot().passages().size()));
                var prepared = prompts.build(plan.question(), result.snapshot(), summary, historyMessages, attachmentContext.text());
                Map<String, Object> promptExtra = new LinkedHashMap<>();
                promptExtra.put("citationCount", prepared.citations().size());
                if (properties.isRetrievalDiagnosticsEnabled()) {
                    promptExtra.put("snapshotId", result.snapshot().id());
                    promptExtra.put("sent", prepared.citations());
                }
                promptExtra.put("messageCount", prepared.messages().size());
                trace.completeStage(promptExtra);

                if (quickAnswers != null) {
                    var direct = quickAnswers.select(plan.question(), result.snapshot(),
                            result.quality() == RetrievalPipeline.Quality.SUFFICIENT,
                            !historyMessages.isEmpty(), summary != null && !summary.isBlank(),
                            attachmentContext.present());
                    if (direct.attempted()) {
                        trace.startStage("LLM_PROVIDER", "JEV 快速直答", "JevQuickAnswerService", "select",
                                Map.of("mode", "jev-direct", "reason", direct.reason()));
                        trace.completeStage(Map.of("selected", direct.selected(), "confidence", direct.confidence(),
                                "citationIndex", direct.citation() == null ? 0 : direct.citation().index()));
                    }
                    if (direct.selected() && GroundingService.citationCount(direct.text(), prepared.citations().size()) == 1) {
                        if (!pipeline.sourcesCurrent(request.kbIds(), result.snapshot(), control)) {
                            finishWithoutEvidence(EvidenceState.UNVERIFIED, attachmentContext.present());
                            return;
                        }
                        phase = "model";
                        progress("answer");
                        sources = prepared.citations();
                        delta(direct.text());
                        succeed();
                        return;
                    }
                }

                if (grounding == null || !grounding.canReview()) {
                    showRetrievedText(result.snapshot(), control, attachmentContext.present());
                    return;
                }
                // Keep model output private until the entire answer, including its last citation, is checked.
                phase = "model";
                progress("answer");
                String modelId = attachmentContext.imageRefs().isEmpty()
                        ? models.getChat().getDefaultModel() : attachments.visionModel();
                String candidate = GroundingService.normalize(bufferedAnswer(modelId,
                        attachments.withImages(prepared.messages(), attachmentContext), "retrieval"));
                control.check();
                trace.completeStage(Map.of("pendingReview", true));
                progress("verify");
                phase = "grounding";
                trace.startStage("GROUNDING", "核验回答与引用", "GroundingService", "review", Map.of());
                var status = grounding.review(plan.question(), candidate,
                        result.snapshot(), attachmentContext.text(), deadlineMillis - System.currentTimeMillis() - 500);
                control.check();
                if (status == EvidenceState.INSUFFICIENT && !attachmentContext.present()
                        && grounding.optedIn(request.kbIds())) {
                    status = grounding.reviewMiss(plan.question(), result, diagnostic,
                            deadlineMillis - System.currentTimeMillis() - 500);
                    control.check();
                }
                if ((status.supported() || status == EvidenceState.NO_EVIDENCE)
                        && !pipeline.sourcesCurrent(request.kbIds(), result.snapshot(), control))
                    status = EvidenceState.UNVERIFIED;
                trace.completeStage(Map.of("evidenceState", status.name()));
                if (status == EvidenceState.UNVERIFIED && !grounding.canReview()
                        && !attachmentContext.present()) {
                    showRetrievedText(result.snapshot(), control, false);
                    return;
                }
                if (status.supported()) {
                    sources = GroundingService.citationCount(candidate, prepared.citations().size()) > 0
                            ? prepared.citations() : List.of();
                    delta(candidate);
                    succeed();
                } else {
                    finishWithoutEvidence(status, attachmentContext.present());
                }
            } catch (RuntimeException failure) {
                var ending = requested.get();
                if (ending == null) {
                    log.warn("RAG task {} failed at {} ({})", registration.taskId(), phase, failure.getClass().getSimpleName());
                    String message = "agent".equals(phase) ? "智能推理失败，请稍后重试或切换至快速问答"
                            : "model".equals(phase)
                            ? "模型调用失败，请检查 API 地址、密钥、模型名或稍后重试"
                            : "知识库检索或证据准备失败，请检查知识库与向量模型";
                    ending = new Ending("FAILED", ChatTaskService.Failure.GENERATION_FAILED, message);
                }
                requestEnd(ending);
            }
        }

        /** With no judge, publish only revalidated excerpts, never an unverified generated claim. */
        private void showRetrievedText(EvidenceSnapshot snapshot, RetrievalPipeline.Control control, boolean hasFiles) {
            if (hasFiles || snapshot.passages().isEmpty()
                    || !pipeline.sourcesCurrent(request.kbIds(), snapshot, control)) {
                finishWithoutEvidence(EvidenceState.UNVERIFIED, hasFiles);
                return;
            }
            phase = "grounding";
            progress("answer");
            sources = snapshot.citations().stream().limit(3).toList();
            trace.startStage("GROUNDING", "仅展示检索原文", "RagChatService", "showRetrievedText", Map.of());
            trace.completeStage(Map.of("mode", "excerpts", "count", sources.size()));
            boolean en = GroundingService.english(request.question());
            delta(en ? "Answer verification is unavailable. These are retrieved excerpts only."
                    : "本轮无法核验生成式回答，以下仅展示检索到的原文片段。");
            for (var source : sources) {
                String excerpt = prefix(source.snippet(), 600).replaceAll("\\R", "\n    ");
                delta("\n\n" + (en ? "Excerpt " : "原文 ") + "[来源" + source.index() + "]\n\n    " + excerpt);
            }
            succeed();
        }

        private void answerWithAgent() {
            phase = "agent";
            progress("plan");
            trace.startStage("AGENT", "智能推理", "AgentChat", "execute", Map.of("kbIds", request.kbIds()));
            var context = attachments.context(userId, registration.conversationId(), registration.userMessageId());
            var call = agent.open(new AgentChat.Turn(registration.taskId(), registration.conversationId(), userId,
                    request.question(), request.kbIds(), context, deadlineMillis));
            agentCall = call;
            if (ended.get() || requested.get() != null) {
                call.cancel();
                return;
            }
            var reply = call.execute(this::progress);
            if (ended.get() || requested.get() != null) return;
            var state = reply.evidenceState() == null ? EvidenceState.UNVERIFIED : reply.evidenceState();
            int citations = GroundingService.citationCount(reply.answer(), reply.sources().size());
            if ((state.supported() && (citations < 0 || (citations == 0 && !context.present())))
                    || (state == EvidenceState.NO_EVIDENCE && !reply.sources().isEmpty())) {
                state = EvidenceState.UNVERIFIED;
            }
            sources = state.supported() ? reply.sources() : List.of();
            var detail = new LinkedHashMap<String, Object>();
            detail.put("runs", List.of(reply.runId()));
            detail.put("tools", reply.tools());
            if (reply.jev() != null) detail.put("jev", reply.jev());
            if (!reply.decisions().isEmpty()) detail.put("jevDecisions", reply.decisions());
            detail.put("snapshotId", reply.snapshotId());
            detail.put("citationCount", sources.size());
            detail.put("evidenceState", state.name());
            if (properties.isRetrievalDiagnosticsEnabled()) detail.put("sent", sources);
            trace.completeStage(detail);
            progress("answer");
            if (!state.supported()) {
                finishWithoutEvidence(state, context.present());
                return;
            }
            delta(reply.answer());
            succeed();
        }

        private void finishWithoutEvidence(EvidenceState state, boolean hasAttachments) {
            sources = List.of();
            progress("answer");
            phase = "grounding";
            String refusal = GroundingService.notice(state, request.question(), properties.getFallbackFixedMessage());
            boolean allow = !ended.get() && requested.get() == null && System.currentTimeMillis() < deadlineMillis
                    && grounding != null && grounding.allowsGeneral(request.kbIds(), state, hasAttachments);
            trace.startStage("GROUNDING", "回答依据与兜底策略", "GroundingService", "allowsGeneral",
                    Map.of("evidenceState", state.name()));
            trace.completeStage(Map.of("fallbackAllowed", allow));
            if (!allow) {
                delta(refusal);
                succeed();
                return;
            }
            // Never pass history, summary, rewritten queries, documents, attachments, tools or a Keel session.
            var messages = prompts.systemMessages(request.question(), GroundingService.GENERAL_RULES, null, List.of());
            String body = bufferedAnswer(models.getChat().getDefaultModel(), messages, "general-fallback");
            if (ended.get() || requested.get() != null) return;
            phase = "grounding";
            String labeled = grounding.allowsGeneral(request.kbIds(), state, hasAttachments)
                    ? GroundingService.labelGeneral(body, refusal, request.question()) : refusal;
            trace.completeStage(Map.of("generalAnswer", !labeled.equals(refusal)));
            delta(labeled);
            succeed();
        }

        private String bufferedAnswer(String modelId, List<ChatMessage> messages, String mode) {
            StringBuilder draft = new StringBuilder();
            int[] length = {0};
            generate(modelId, messages, mode, text -> {
                if (ended.get() || requested.get() != null) throw new CancellationException("任务已结束");
                length[0] += text.codePointCount(0, text.length());
                if (length[0] > properties.getMaxAnswerChars()) throw new ClientException("回答超过长度上限");
                draft.append(text);
            });
            return draft.toString();
        }

        private void answerDirect(String system, String summary, List<ChatMessage> historyMessages) {
            phase = "model";
            progress("answer");
            if (ended.get() || requested.get() != null) return;
            var messages = prompts.systemMessages(request.question(), system, summary, historyMessages);
            streamAnswer(models.getChat().getDefaultModel(), messages, "direct");
        }

        private void answerAttachments(ChatAttachmentService.Context context, String summary,
                                       List<ChatMessage> historyMessages) {
            phase = "attachments";
            progress("answer");
            if (ended.get() || requested.get() != null) return;
            var messages = prompts.attachmentMessages(request.question(), context.text(), summary, historyMessages);
            String modelId = context.imageRefs().isEmpty() ? models.getChat().getDefaultModel() : attachments.visionModel();
            streamAnswer(modelId, attachments.withImages(messages, context), "attachments");
        }

        private void streamAnswer(String modelId, List<ChatMessage> messages, String mode) {
            generate(modelId, messages, mode, this::delta);
            if (ended.get() || requested.get() != null) return;
            trace.completeStage(Map.of());
            succeed();
        }

        private void generate(String modelId, List<ChatMessage> messages, String mode, ChatClient.DeltaListener listener) {
            if (ended.get() || requested.get() != null) return;
            phase = "model";
            trace.startStage("LLM_PROVIDER", "模型流式生成", "ChatClient", "newCall",
                    Map.of("modelId", Objects.toString(modelId, ""), "mode", mode));
            var call = client.newCall(new ChatRequest(modelId, messages, properties.getMaxOutputTokens(), properties.getTemperature()));
            modelCall.set(call);
            if (ended.get() || requested.get() != null) {
                call.cancel();
                return;
            }
            limits.chat.call(() -> {
                if (!ended.get() && requested.get() == null) call.execute(listener);
                return null;
            });
        }

        private List<ChatMessage> historyMessages(List<RagHistoryStore.Turn> turns) {
            var selected = new ArrayList<ChatMessage>();
            int remaining = properties.getMaxHistoryChars();
            int count = 0;
            for (int i = turns.size() - 1; i >= 0 && count < properties.getHistoryKeepTurns(); i--) {
                var turn = turns.get(i);
                int size = turn.question().codePointCount(0, turn.question().length()) + turn.answer().codePointCount(0, turn.answer().length());
                if (size > remaining) break;
                selected.add(0, new ChatMessage(ChatMessage.Role.ASSISTANT, turn.answer()));
                selected.add(0, new ChatMessage(ChatMessage.Role.USER, turn.question()));
                remaining -= size;
                count++;
            }
            return selected;
        }

        private String prefix(String value, int max) {
            int points = Math.min(max, value.codePointCount(0, value.length()));
            return value.substring(0, value.offsetByCodePoints(0, points));
        }

        void delta(String text) {
            synchronized (stateLock) {
                if (ended.get() || requested.get() != null) throw new CancellationException("任务已结束");
                int length = text.codePointCount(0, text.length());
                if (length > properties.getMaxAnswerChars() - answerChars) throw new ClientException("回答超过长度上限");
                answer.append(text);
                answerChars += length;
                sequence++;
                if (!text.isEmpty()) trace.markFirstToken();
            }
            scheduleFlush();
        }

        void succeed() {
            var pending = requested.get();
            if (pending != null) { finish(pending); return; }
            finish(new Ending("SUCCESS", null, null));
        }

        void requestEnd(Ending ending) {
            requested.compareAndSet(null, ending);
            var activeAgent = agentCall;
            if (activeAgent != null) activeAgent.cancel();
            var call = modelCall.get();
            if (call != null) call.cancel();
            finish(requested.get());
        }

        void heartbeat() {
            Subscriber sub = activeSubscriber.get();
            synchronized (stateLock) {
                if (ended.get() || sub == null || sub.closed.get() || sub.scheduled) return;
                sub.heartbeatPending = true;
            }
            scheduleFlush(sub);
        }

        private void finish(Ending ending) {
            if (!ended.compareAndSet(false, true)) return;
            String text;
            synchronized (stateLock) { text = answer.toString(); }
            var savedSources = sources;
            String status = null;
            String error = ending.error();
            ScheduledFuture<?> oldGrace;
            try {
                phase = "persist";
                try {
                    boolean changed = switch (ending.status()) {
                        case "SUCCESS" -> tasks.complete(userId, registration.taskId(), text, savedSources);
                        case "CANCELLED" -> tasks.cancel(userId, registration.taskId(), text, savedSources);
                        default -> tasks.fail(userId, registration.taskId(), text, savedSources, ending.failure());
                    };
                    status = changed ? ending.status() : tasks.state(userId, registration.taskId()).status();
                    if ("RUNNING".equals(status)) {
                        tasks.fail(userId, registration.taskId(), null, List.of(), ChatTaskService.Failure.TIMEOUT);
                        status = tasks.state(userId, registration.taskId()).status();
                        error = "问答已超时，结果未发布";
                    }
                } catch (RuntimeException persistenceFailure) {
                    log.warn("RAG task {} failed during persistence ({})", registration.taskId(), persistenceFailure.getClass().getSimpleName());
                    status = recoverPersistenceFailure();
                    error = "回答保存失败，请刷新会话历史确认";
                }
                synchronized (stateLock) {
                    terminalStatus = status;
                    terminalError = error;
                    terminalSources = savedSources;
                    terminalReady = true;
                    oldGrace = graceFuture;
                    graceFuture = null;
                }
                if (oldGrace != null) oldGrace.cancel(false);
                scheduleFlush();
                if (!request.agent() && "SUCCESS".equals(status)) {
                    summaryDispatcher.dispatchPostTurn(userId, registration.conversationId(), registration.taskId());
                }
            } finally {
                trace.finish(status, error, answerChars);
                var call = modelCall.get();
                if (call != null) call.cancel();
                if (deadline != null) deadline.cancel(false);
                if (heartbeat != null) heartbeat.cancel(false);
                running.remove(registration.taskId(), this);
                if (cluster != null) cluster.finish(registration.taskId(), this);
                // 正在检索的工作仍占用线程，须等退出后再归还容量。
                discardQueuedWork();
            }
        }

        private String recoverPersistenceFailure() {
            try {
                String status = tasks.state(userId, registration.taskId()).status();
                if ("RUNNING".equals(status)) {
                    // 正文写入失败时不再次写入同一正文，仅登记失败终态。
                    tasks.fail(userId, registration.taskId(), null, List.of(), ChatTaskService.Failure.GENERATION_FAILED);
                    status = tasks.state(userId, registration.taskId()).status();
                }
                return status;
            } catch (RuntimeException unavailable) {
                log.warn("RAG task {} awaits persistent timeout recovery", registration.taskId());
                return "FAILED";
            }
        }

        private RagEvents.Finish completion(String status) {
            return new RagEvents.Finish(registration.conversationId(), registration.taskId(), registration.messageId(), status);
        }

        private void progress(String stage) {
            synchronized (stateLock) {
                if (ended.get() || requested.get() != null) return;
                currentStage = stage;
            }
            scheduleFlush();
        }
    }
}
