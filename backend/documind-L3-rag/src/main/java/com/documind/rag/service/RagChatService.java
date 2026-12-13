package com.documind.rag.service;

import com.documind.foundation.exceptions.ClientException;
import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.config.RagExecutionConfiguration;
import com.documind.rag.controller.dto.RagChatRequest;
import com.documind.rag.history.RagHistoryStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.documind.rag.prompt.*;
import com.documind.rag.retrieval.AgenticRetrievalOrchestrator;
import com.documind.rag.retrieval.AdaptiveRag;
import com.documind.repository.rerank.ResourceLimiter;
import com.documind.rag.retrieval.MinimalAgentOrchestrator;
import com.documind.rag.retrieval.RagRetrievalService;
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
    private AdaptiveRag adaptive;
    private ResourceLimiter limits;

    @Autowired
    public void configureAdaptive(AdaptiveRag adaptive, ResourceLimiter limits) {
        this.adaptive = adaptive;
        this.limits = limits;
    }

    private final ChatTaskService tasks;
    private final RagRetrievalService retrieval;
    private final RagPromptBuilder prompts;
    private final ChatAttachmentService attachments;
    private final RagHistoryStore history;
    private final QueryTermNormalizer terms;
    private final QueryRewriteService rewrite;
    private final ObjectMapper json;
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
    private final Optional<AgenticRetrievalOrchestrator> agenticRetrieval;
    private final Optional<MinimalAgentOrchestrator> minimalAgent;

    public RagChatService(ChatTaskService tasks, RagRetrievalService retrieval, RagPromptBuilder prompts,
                          RagHistoryStore history, QueryTermNormalizer terms, QueryRewriteService rewrite, ObjectMapper json,
                          ChatClient client, AiModelProperties models, RagChatProperties properties,
                          @Qualifier("ragChatExecutor") Executor executor,
                          @Qualifier("ragChatDeadlines") ScheduledExecutorService deadlines, ChatAttachmentService attachments,
                          RagTraceRecorder traceRecorder) {
        this(tasks, retrieval, prompts, history, terms, rewrite, json, client, models, properties,
                executor, deadlines, attachments, traceRecorder,
                new AsyncConversationSummaryDispatcher(history, client, models, properties, json, executor, deadlines),
                Optional.empty(), Optional.empty());
    }

    public RagChatService(ChatTaskService tasks, RagRetrievalService retrieval, RagPromptBuilder prompts,
                          RagHistoryStore history, QueryTermNormalizer terms, QueryRewriteService rewrite, ObjectMapper json,
                          ChatClient client, AiModelProperties models, RagChatProperties properties,
                          @Qualifier("ragChatExecutor") Executor executor,
                          @Qualifier("ragChatDeadlines") ScheduledExecutorService deadlines, ChatAttachmentService attachments,
                          RagTraceRecorder traceRecorder, ConversationSummaryDispatcher summaryDispatcher) {
        this(tasks, retrieval, prompts, history, terms, rewrite, json, client, models, properties,
                executor, deadlines, attachments, traceRecorder, summaryDispatcher, Optional.empty(), Optional.empty());
    }

    public RagChatService(ChatTaskService tasks, RagRetrievalService retrieval, RagPromptBuilder prompts,
                          RagHistoryStore history, QueryTermNormalizer terms, QueryRewriteService rewrite, ObjectMapper json,
                          ChatClient client, AiModelProperties models, RagChatProperties properties,
                          @Qualifier("ragChatExecutor") Executor executor,
                          @Qualifier("ragChatDeadlines") ScheduledExecutorService deadlines, ChatAttachmentService attachments,
                          RagTraceRecorder traceRecorder, ConversationSummaryDispatcher summaryDispatcher,
                          Optional<AgenticRetrievalOrchestrator> agenticRetrieval) {
        this(tasks, retrieval, prompts, history, terms, rewrite, json, client, models, properties,
                executor, deadlines, attachments, traceRecorder, summaryDispatcher, agenticRetrieval, Optional.empty());
    }

    public RagChatService(ChatTaskService tasks, RagRetrievalService retrieval, RagPromptBuilder prompts,
                          RagHistoryStore history, QueryTermNormalizer terms, QueryRewriteService rewrite, ObjectMapper json,
                          ChatClient client, AiModelProperties models, RagChatProperties properties,
                          @Qualifier("ragChatExecutor") Executor executor,
                          @Qualifier("ragChatDeadlines") ScheduledExecutorService deadlines, ChatAttachmentService attachments,
                          RagTraceRecorder traceRecorder, ConversationSummaryDispatcher summaryDispatcher,
                          Optional<AgenticRetrievalOrchestrator> agenticRetrieval,
                          Optional<MinimalAgentOrchestrator> minimalAgent) {
        this(tasks, retrieval, prompts, history, terms, rewrite, json, client, models, properties,
                executor, Runnable::run, deadlines, attachments, traceRecorder, summaryDispatcher,
                agenticRetrieval, minimalAgent);
    }

    @Autowired
    public RagChatService(ChatTaskService tasks, RagRetrievalService retrieval, RagPromptBuilder prompts,
                          RagHistoryStore history, QueryTermNormalizer terms, QueryRewriteService rewrite, ObjectMapper json,
                          ChatClient client, AiModelProperties models, RagChatProperties properties,
                          @Qualifier("ragChatExecutor") Executor executor,
                          @Qualifier("ragSseExecutor") Executor sseExecutor,
                          @Qualifier("ragChatDeadlines") ScheduledExecutorService deadlines, ChatAttachmentService attachments,
                          RagTraceRecorder traceRecorder, ConversationSummaryDispatcher summaryDispatcher,
                          Optional<AgenticRetrievalOrchestrator> agenticRetrieval,
                          Optional<MinimalAgentOrchestrator> minimalAgent) {
        this.tasks = tasks;
        this.retrieval = retrieval;
        this.prompts = prompts;
        this.attachments = attachments;
        this.traceRecorder = traceRecorder;
        this.summaryDispatcher = summaryDispatcher;
        this.agenticRetrieval = agenticRetrieval == null ? Optional.empty() : agenticRetrieval;
        this.minimalAgent = minimalAgent == null ? Optional.empty() : minimalAgent;
        this.history = history;
        this.terms = terms;
        this.rewrite = rewrite;
        this.json = json;
        this.client = client;
        this.models = models;
        this.properties = properties;
        this.executor = executor;
        this.sseExecutor = sseExecutor == null ? Runnable::run : sseExecutor;
        this.deadlines = deadlines;
        slots = new Semaphore(properties.getMaxConcurrentTasks() + properties.getMaxQueuedTasks());
    }

    public Start start(String userId, RagChatRequest request) {
        if (closed.get()) throw new ClientException("服务正在关闭，请稍后重试");
        if (!slots.tryAcquire()) {
            var existing = tasks.existing(userId, request);
            if (existing != null) return new Start(existing, null);
            throw new ClientException("问答服务繁忙，请稍后重试");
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
        try {
            emitter.send(SseEmitter.event().name(RagEvents.META)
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
        return emitter;
    }

    public void stop(String userId, String taskId) {
        var state = tasks.state(userId, taskId);
        if (!"RUNNING".equals(state.status())) return;
        var task = running.get(taskId);
        if (task != null && task.userId.equals(userId)) {
            task.requestEnd(new Ending("CANCELLED", null, null));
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

    private final class Running {
        final String userId;
        final RagChatRequest request;
        final ChatTaskService.Registration registration;
        final SseEmitter initialEmitter;
        final long deadlineMillis;
        final AtomicBoolean ended = new AtomicBoolean();
        final AtomicReference<Ending> requested = new AtomicReference<>();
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

        void initialize() {
            if (ended.get()) return;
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
            sub.closed.set(true);
            if (completeEmitter) {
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

                // 【业务节点 2: 专有名词与同义词映射归一化】
                // 将用户口语化用词根据映射表替换为专业术语（如"报销" -> "差旅报销细则"）
                phase = "normalize";
                trace.startStage("NORMALIZE", "术语归一化", "QueryTermNormalizer",
                        "normalize", Map.of("original", question));
                try {
                    String normalized = terms.normalize(question);
                    trace.completeStage(question.equals(normalized)
                            ? Map.of("changed", false) : Map.of("changed", true, "normalized", normalized));
                    question = normalized;
                } catch (RuntimeException failure) {
                    log.warn("RAG task {} term mapping unavailable ({})", registration.taskId(), failure.getClass().getSimpleName());
                    trace.failStage("术语映射不可用，已使用原始查询");
                }

                var rewriteHistory = new ArrayList<ChatMessage>();
                if (summary != null && !summary.isBlank()) rewriteHistory.add(new ChatMessage(ChatMessage.Role.USER, "对话摘要：" + prefix(summary, properties.getMaxSummaryChars())));
                rewriteHistory.addAll(historyMessages);

                if (properties.isAdaptiveEnabled()) {
                    adaptiveAnswer(question, rewriteHistory, summary, historyMessages, attachmentContext);
                    return;
                }

                // 【业务节点 3: 查询重写、意图分流与子问题扩展】
                // 结合历史多轮对话消除代词指代，在同一次调用中识别是否需要查库，发散生成多角度子查询以提升召回率
                phase = "rewrite";
                progress("understand");
                trace.startStage("REWRITE", "查询改写与意图分流", "QueryRewriteService",
                        "understand", Map.of("question", question));
                var understood = rewrite.understand(
                        question, rewriteHistory, attachmentContext.present(),
                        models.getChat().getDefaultModel(), this::intermediate);
                if (ended.get() || requested.get() != null) return;
                if (understood == null) {
                    understood = new QueryRewriteService.RewriteResult(
                            QueryRewriteService.QueryIntent.KB_SEARCH, List.of(question));
                }
                boolean hasHistory = !historyMessages.isEmpty() || (summary != null && !summary.isBlank());
                var intent = resolveIntent(understood.intent(), attachmentContext.present(), hasHistory);
                var queries = understood.queries() == null || understood.queries().isEmpty()
                        ? List.of(question)
                        : understood.queries();
                trace.completeStage(Map.of(
                        "intent", intent.name(),
                        "needsAgent", understood.needsAgent(),
                        "retrievalSkipped", intent != QueryRewriteService.QueryIntent.KB_SEARCH,
                        "queries", queries));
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

                // 【业务节点 4: 在用户指定的知识库中检索】
                // 混合检索（pgvector 向量 + BM25/FTS + 实体/反馈补丁）+ 倒数排名融合 (RRF) + 重排
                phase = "retrieval";
                progress("retrieve");
                var targets = request.kbIds().stream()
                        .distinct().map(id -> new RagRetrievalService.Target(id, queries, 0)).toList();
                trace.startStage("RETRIEVAL", "混合检索与重排", "RagRetrievalService",
                        "retrieveRouted", Map.of("kbIds", targets.stream()
                                .map(RagRetrievalService.Target::kbId).toList()));
                var diagnostic =
                        properties.isRetrievalDiagnosticsEnabled() && trace != null
                                ? new RetrievalDiagnostics()
                                : null;
                java.util.function.BooleanSupplier cancelled =
                        () -> ended.get() || requested.get() != null;
                var result =
                        diagnostic == null
                                ? retrieval.retrieveRouted(targets, cancelled)
                                : retrieval.retrieveRouted(
                                        targets,
                                        cancelled,
                                        properties.getFeedbackKinds(),
                                        null,
                                        diagnostic);
                if (ended.get() || requested.get() != null) return;
                trace.completeStage(
                        diagnostic == null
                                ? Map.<String, Object>of("evidenceCount", result.size())
                                : Map.<String, Object>of(
                                        "evidenceCount",
                                        result.size(),
                                        "stages",
                                        diagnostic.stages(),
                                        "positions",
                                        diagnostic.positions()));
                if (minimalAgent.isPresent() && properties.isMinimalAgentEnabled()) {
                    phase = "agentic";
                    progress("retrieve");
                    trace.startStage("MINIMAL_AGENT", "极简代理按需补查与精读",
                            "MinimalAgentOrchestrator", "refine",
                            Map.of("initialEvidenceCount", result.size()));
                    var kbIds = targets.stream().map(RagRetrievalService.Target::kbId).toList();
                    var refined = minimalAgent.get().refine(
                            question, kbIds, result, queries, cancelled, properties.getFeedbackKinds(), this::intermediate);
                    if (ended.get() || requested.get() != null) return;
                    int initialCount = result.size();
                    result = refined.evidence();
                    var agentMeta = new LinkedHashMap<String, Object>();
                    agentMeta.put("steps", refined.steps());
                    agentMeta.put("searchCalls", refined.searchCalls());
                    agentMeta.put("readCalls", refined.readCalls());
                    agentMeta.put("readChunkCount", refined.readChunkCount());
                    agentMeta.put("initialEvidenceCount", initialCount);
                    agentMeta.put("finalEvidenceCount", result.size());
                    agentMeta.put("addedEvidenceCount", refined.addedEvidenceCount());
                    agentMeta.put("earlyStopReason", refined.earlyStopReason());
                    agentMeta.put("degraded", refined.degraded());
                    trace.completeStage(agentMeta);
                }

                if (result.isEmpty()) {
                    if (attachmentContext.present()) {
                        answerAttachments(attachmentContext, summary, historyMessages);
                        return;
                    }
                    var groundingMode = properties.getGroundingMode();
                    if (groundingMode == RagChatProperties.GroundingMode.OPEN) {
                        answerDirect("你是知识库问答助手。当前知识库未检索到相关资料，请直接运用你自身的知识清晰、准确地回答问题，使用与提问相同的语言作答，不得编造知识库来源编号。",
                                summary, historyMessages);
                        return;
                    }
                    if (groundingMode == RagChatProperties.GroundingMode.HYBRID_LABELED) {
                        answerDirect("你是知识库问答助手。当前知识库未检索到直接原文，请先用一句话简短说明“知识库未命中相关原文，以下基于通用知识回答”，然后直接运用你自身的知识清晰、准确地回答问题，使用与提问相同的语言作答，不得编造知识库来源编号。",
                                summary, historyMessages);
                        return;
                    }
                    if (properties.getFallbackStrategy() == RagChatProperties.FallbackStrategy.MODEL) {
                        answerDirect("你是 DocuMind 知识库问答助手。当前知识库未检索到与用户问题直接相关的证据。请明确告知用户知识库中暂无相关资料，严禁编造知识库内容或来源编号，并可简要给出补充资料或调整提问方向的建议。",
                                summary, historyMessages);
                        return;
                    }
                    delta(properties.getFallbackFixedMessage());
                    succeed();
                    return;
                }

                if (!(minimalAgent.isPresent() && properties.isMinimalAgentEnabled())
                        && agenticRetrieval.isPresent()
                        && properties.isAgenticRetrievalEnabled()) {
                    phase = "agentic";
                    progress("retrieve");
                    trace.startStage("AGENTIC_RETRIEVAL", "证据充分性评估与补查",
                            "AgenticRetrievalOrchestrator", "refine",
                            Map.of("initialEvidenceCount", result.size()));
                    var kbIds = targets.stream().map(RagRetrievalService.Target::kbId).toList();
                    var refined = agenticRetrieval.get().refine(
                            question, kbIds, result, cancelled, properties.getFeedbackKinds(),
                            this::intermediate, understood.queryType());
                    if (ended.get() || requested.get() != null) return;
                    int initialCount = result.size();
                    result = refined.evidence();
                    var agenticMeta = new LinkedHashMap<String, Object>();
                    agenticMeta.put("round1Sufficient", refined.round1Sufficient());
                    agenticMeta.put("followUpRounds", refined.followUpRounds());
                    agenticMeta.put("followUpQueries", refined.followUpQueries());
                    agenticMeta.put("unresolvedGaps", refined.unresolvedGaps());
                    agenticMeta.put("initialEvidenceCount", initialCount);
                    agenticMeta.put("finalEvidenceCount", result.size());
                    agenticMeta.put("addedEvidenceCount", refined.addedEvidenceCount());
                    agenticMeta.put("degraded", refined.degraded());
                    trace.completeStage(agenticMeta);
                }

                // 【业务节点 5: 上下文组装与溯源引用构建】
                // 拼接证据片段、历史摘要并计算 Token 预算，生成结构化引用源 (Citations)
                phase = "prompt";
                trace.startStage("PROMPT", "上下文构建", "RagPromptBuilder",
                        "build", Map.of("evidenceCount", result.size()));
                var prepared = prompts.build(request.question(), result, summary, historyMessages, attachmentContext.text());
                sources = prepared.citations();
                Map<String, Object> promptExtra = new LinkedHashMap<>();
                promptExtra.put("citationCount", prepared.citations().size());
                if (diagnostic != null) promptExtra.put("sent", prepared.citations());
                promptExtra.put("messageCount", prepared.messages().size());
                trace.completeStage(promptExtra);

                // 【业务节点 6: 大模型流式推断与 SSE 实时输出】
                // 调用 ChatClient 流式获取模型 Token 并通过 SseEmitter 实时推送前端打字机效果
                phase = "model";
                progress("answer");
                String modelId = attachmentContext.imageRefs().isEmpty()
                        ? models.getChat().getDefaultModel() : attachments.visionModel();
                streamAnswer(modelId, attachments.withImages(prepared.messages(), attachmentContext), "retrieval");
            } catch (RuntimeException failure) {
                var ending = requested.get();
                if (ending == null) {
                    log.warn("RAG task {} failed at {} ({})", registration.taskId(), phase, failure.getClass().getSimpleName());
                    String message = "model".equals(phase)
                            ? "模型调用失败，请检查 API 地址、密钥、模型名或稍后重试"
                            : "知识库检索或证据准备失败，请检查知识库与向量模型";
                    ending = new Ending("FAILED", ChatTaskService.Failure.GENERATION_FAILED, message);
                }
                requestEnd(ending);
            }
        }

        private void adaptiveAnswer(String question, List<ChatMessage> turns, String summary,
                                    List<ChatMessage> history, ChatAttachmentService.Context attachmentsContext) {
            String model = models.getChat().getDefaultModel();
            phase = "rewrite";
            progress("understand");
            trace.startStage("REWRITE", "上下文依赖判断", "AdaptiveRag", "preprocess", Map.of());
            String query = adaptive.preprocess(question, turns, model, this::intermediate);
            trace.completeStage(Map.of("rewritten", !query.equals(question)));

            phase = "retrieval";
            progress("retrieve");
            var ids = request.kbIds().stream().distinct().toList();
            trace.startStage("RETRIEVAL", "自适应检索", "AdaptiveRag", "run", Map.of("kbIds", ids));
            var result = adaptive.run(query, ids, model, this::intermediate,
                    () -> ended.get() || requested.get() != null, deadlineMillis);
            if (ended.get() || requested.get() != null) return;
            trace.completeStage(Map.of("rounds", result.rounds(), "evidenceCount", result.evidence().size(),
                    "evidenceStatus", result.status().name(), "knowledgeAllowed", properties.isAdaptiveAllowKnowledge()));
            if (result.evidence().isEmpty() || (!properties.isAdaptiveAllowKnowledge()
                    && result.status() != AdaptiveRag.Status.SUFFICIENT)) {
                if (attachmentsContext.present()) {
                    answerAttachments(attachmentsContext, summary, history);
                    return;
                }
                if (properties.isAdaptiveAllowKnowledge()) {
                    var messages = prompts.systemMessages(query,
                            "本轮没有可引用的知识库资料。使用自身知识和推理直接回答，并简短标明来自模型知识。"
                            + "不编造引用、私人信息或未见过的文档内容。不确定时给出最合理的推断及其局限。",
                            summary, history);
                    streamAnswer(model, messages, "adaptive-knowledge");
                } else {
                    delta(properties.getFallbackFixedMessage());
                    succeed();
                }
                return;
            }
            phase = "prompt";
            trace.startStage("PROMPT", "上下文构建", "RagPromptBuilder", "build", Map.of());
            var prepared = prompts.build(query, result.evidence(), summary, history, attachmentsContext.text());
            sources = prepared.citations();
            trace.completeStage(Map.of("citationCount", sources.size(), "sentIds", sources.stream()
                    .map(c -> c.kbId() + ":" + c.chunkId()).toList()));
            progress("answer");
            String answerModel = attachmentsContext.imageRefs().isEmpty() ? model : attachments.visionModel();
            streamAnswer(answerModel, attachments.withImages(prepared.messages(), attachmentsContext), "adaptive");
        }

        private QueryRewriteService.QueryIntent resolveIntent(
                QueryRewriteService.QueryIntent rawIntent, boolean hasAttachment, boolean hasHistory) {
            if (!properties.isIntentRoutingEnabled() || rawIntent == null) {
                return QueryRewriteService.QueryIntent.KB_SEARCH;
            }
            return switch (rawIntent) {
                case ATTACHMENT_ONLY -> hasAttachment
                        ? QueryRewriteService.QueryIntent.ATTACHMENT_ONLY
                        : QueryRewriteService.QueryIntent.KB_SEARCH;
                case SUMMARIZE -> hasHistory
                        ? QueryRewriteService.QueryIntent.SUMMARIZE
                        : QueryRewriteService.QueryIntent.KB_SEARCH;
                case CHITCHAT -> QueryRewriteService.QueryIntent.CHITCHAT;
                case KB_SEARCH -> QueryRewriteService.QueryIntent.KB_SEARCH;
            };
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
            if (properties.isAdaptiveEnabled()) {
                limits.chat.call(() -> {
                    if (!ended.get() && requested.get() == null) call.execute(this::delta);
                    return null;
                });
            } else call.execute(this::delta);
            if (ended.get() || requested.get() != null) return;
            trace.completeStage(Map.of());
            succeed();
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

        private String intermediate(ChatRequest request) {
            return properties.isAdaptiveEnabled() ? limits.chat.call(() -> executeIntermediate(request))
                    : executeIntermediate(request);
        }

        private String executeIntermediate(ChatRequest request) {
            if (ended.get() || requested.get() != null) throw new CancellationException("任务已结束");
            var call = client.newCall(request);
            modelCall.set(call);
            if (ended.get() || requested.get() != null) { call.cancel(); throw new CancellationException("任务已结束"); }
            var text = new StringBuilder();
            try {
                call.execute(delta -> {
                    if (ended.get() || requested.get() != null) throw new CancellationException("任务已结束");
                    if (text.length() + delta.length() > 12000) throw new ClientException("中间模型输出过长");
                    text.append(delta);
                });
                if (ended.get() || requested.get() != null) throw new CancellationException("任务已结束");
                return text.toString();
            } finally { modelCall.compareAndSet(call, null); }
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
                if ("SUCCESS".equals(status)) {
                    summaryDispatcher.dispatchPostTurn(userId, registration.conversationId(), registration.taskId());
                }
            } finally {
                trace.finish(status, error, answerChars);
                var call = modelCall.get();
                if (call != null) call.cancel();
                if (deadline != null) deadline.cancel(false);
                if (heartbeat != null) heartbeat.cancel(false);
                running.remove(registration.taskId(), this);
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
