package com.documind.agent;

import cn.hutool.crypto.digest.DigestUtil;
import com.documind.rag.service.AgentChat;
import com.documind.repository.chat.ChatClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.client.KeelClient;
import com.keel.protocol.RunResult;
import com.keel.protocol.RunStatus;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

@Slf4j
record KeelAgentChat(KeelClient client, AgentStore store, String agentId, ObjectMapper json, AgentAttachments attachments) implements AgentChat {

    @Override public Call open(Turn turn) { return new Query(turn); }

    private final class Query implements Call {
        private final Turn turn;
        private final AtomicReference<String> active = new AtomicReference<>();
        private final AtomicReference<ChatClient.Call> vision = new AtomicReference<>();
        private final AtomicReference<Thread> worker = new AtomicReference<>();
        private volatile boolean stopped;

        Query(Turn turn) { this.turn = turn; }

        @Override public Reply execute(Consumer<String> progress) {
            worker.set(Thread.currentThread());
            try {
                check();
                if (!turn.attachments().imageRefs().isEmpty()) progress.accept("vision");
                var input = attachments.prepare(turn, vision, this::check);
                check();
                String session = store.session(turn, () -> client.createSession(turn.userId(), agentId));
                var task = new AgentTask(input, session);
                store.open(task);
                try {
                    var result = query(session, progress);
                    var saved = verified(result);
                    check();
                    return new Reply(result.getAnswer(), List.copyOf(saved.sources), saved.snapshot,
                            result.getRunId(), List.copyOf(saved.tools), saved.jev,
                            saved.receipts.stream().map(r -> new DecisionTiming(r.stage(), r.step(),
                                    r.verdict(), r.fallback(), r.elapsedMs())).toList(), saved.evidenceState);
                } finally {
                    try { store.close(turn.taskId()); }
                    catch (RuntimeException e) { log.warn("Agent task {} will expire by TTL", turn.taskId()); }
                }
            } finally {
                worker.compareAndSet(Thread.currentThread(), null);
            }
        }

        private AgentTask verified(RunResult result) {
            var saved = store.load(turn.taskId());
            // Missing/misrouted hooks must never turn a plain model response into a grounded answer.
            if (!result.getRunId().equals(saved.run) || !DigestUtil.sha256Hex(result.getAnswer()).equals(saved.approved))
                throw new IllegalStateException("回答未经过本轮来源校验");
            return saved;
        }

        private RunResult query(String session, Consumer<String> progress) {
            check();
            var events = client.query(turn.userId(), agentId, session, turn.question(), turn.taskId());
            RunResult result = null;
            try {
                while (events.hasNext()) {
                    var event = events.next();
                    String type = event.getType();
                    if ("accepted".equals(type) || "meta".equals(type)) {
                        if (event.hasResult() && !event.getResult().getRunId().isBlank()) {
                            active.set(event.getResult().getRunId());
                        }
                    } else if (event.hasResult()) {
                        result = event.getResult();
                        active.set(null);
                    }
                    check();
                    if ("progress".equals(type)) {
                        String stage = json.readTree(event.getDataJson()).path("stage").asText();
                        progress.accept(switch (stage) {
                            case "understand" -> "understand";
                            case "tool" -> "research";
                            case "reason" -> "reason";
                            default -> "plan";
                        });
                    }
                }
                if (result == null || result.getStatus() != RunStatus.SUCCESS)
                    throw new IllegalStateException("Keel 未成功完成推理");
                return result;
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("推理进度无效", e);
            } finally {
                cancelActive();
            }
        }

        private void check() {
            if (stopped || Thread.currentThread().isInterrupted() || System.currentTimeMillis() >= turn.deadline())
                throw new CancellationException("推理请求已结束");
        }

        @Override public void cancel() {
            stopped = true;
            var call = vision.get();
            if (call != null) call.cancel();
            cancelActive();
            var thread = worker.get();
            if (thread != null && thread != Thread.currentThread()) thread.interrupt();
        }

        private void cancelActive() {
            String id = active.getAndSet(null);
            if (id == null) return;
            CompletableFuture.runAsync(() -> {
                try { client.cancel(id); }
                catch (RuntimeException e) { log.warn("Keel cancel failed for run {}", id); }
            });
        }
    }
}
