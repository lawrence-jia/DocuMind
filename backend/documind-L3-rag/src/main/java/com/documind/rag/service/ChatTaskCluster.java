package com.documind.rag.service;

import com.documind.foundation.exceptions.ClientException;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.stream.RagEvents;
import com.documind.rag.trace.RagTraceMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Redis holds only the last live snapshot and subscriber lease. PostgreSQL owns terminal states. */
@Slf4j
@Component
@ConditionalOnProperty(name = "rag.cluster.enabled", havingValue = "true")
public class ChatTaskCluster {
    interface Owner {
        void sync();
        void lost();
    }

    private static final DefaultRedisScript<Long> OPEN = new DefaultRedisScript<>("""
            if redis.call('exists',KEYS[1]) == 1 then return 0 end
            redis.call('hset',KEYS[1],'owner',ARGV[1],'seq','0','text','','stage','','sub','local')
            redis.call('expire',KEYS[1],60)
            return 1
            """, Long.class);
    private static final DefaultRedisScript<String> PUBLISH = new DefaultRedisScript<>("""
            local k = KEYS[1]
            if redis.call('hget',k,'owner') ~= ARGV[1] then return 'lost' end
            if redis.call('hexists',k,'stop') == 1 then return 'stop' end
            if ARGV[2] ~= '' then
              redis.call('hset',k,'seq',ARGV[2],'text',ARGV[3],'stage',ARGV[4])
            end
            redis.call('expire',k,60)
            local sub = redis.call('hget',k,'sub')
            if sub == 'local' then return sub end
            if tonumber(redis.call('time')[1]) - tonumber(redis.call('hget',k,'seen')) >= 4 then return 'away' end
            return 'watching'
            """, String.class);
    private static final DefaultRedisScript<List> POLL = new DefaultRedisScript<>("""
            local k = KEYS[1]
            if redis.call('exists',k) == 0 then return {'missing'} end
            if ARGV[2] == 'new' then
              if redis.call('hexists',k,'done') == 1 then return {'done'} end
              redis.call('hset',k,'sub',ARGV[1])
            end
            if redis.call('hget',k,'sub') ~= ARGV[1] then return {'replaced'} end
            if redis.call('hexists',k,'done') == 1 then return {'done'} end
            redis.call('hset',k,'seen',redis.call('time')[1])
            local seq = redis.call('hget',k,'seq')
            local stage = redis.call('hget',k,'stage')
            if seq == ARGV[2] then return {'same',stage} end
            return {'snapshot',stage,seq,redis.call('hget',k,'text')}
            """, List.class);
    private static final DefaultRedisScript<Long> MARK = new DefaultRedisScript<>("""
            if redis.call('exists',KEYS[1]) == 0 then return 0 end
            redis.call('hset',KEYS[1],ARGV[1],'1')
            if ARGV[1] == 'done' then
              redis.call('hdel',KEYS[1],'text')
              redis.call('expire',KEYS[1],5)
            end
            return 1
            """, Long.class);
    private final String node = UUID.randomUUID().toString();
    private final StringRedisTemplate redis;
    private final ChatTaskService tasks;
    private final RagTraceMapper traces;
    private final Executor writers;
    private final Semaphore readers;
    private final ConcurrentMap<String, Owner> owners = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(2,
            r -> new Thread(r, "rag-cluster"));

    public ChatTaskCluster(StringRedisTemplate redis, ChatTaskService tasks, RagTraceMapper traces,
                           @Qualifier("ragSseExecutor") Executor writers, RagChatProperties config) {
        this.redis = redis;
        this.tasks = tasks;
        this.traces = traces;
        this.writers = writers;
        readers = new Semaphore(config.getSseWriterQueueCapacity());
        timer.setRemoveOnCancelPolicy(true);
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void start() {
        timer.scheduleWithFixedDelay(() -> safe(this::leases), 2, 2, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(() -> owners.values().forEach(o -> safe(o::sync)), 0, 200, TimeUnit.MILLISECONDS);
    }

    private String key(String id) { return "documind:chat:live:" + id; }

    void open(String id, Owner owner) {
        if (!Long.valueOf(1).equals(redis.execute(OPEN, List.of(key(id)), node)))
            throw new ClientException("任务已被受理");
        owners.put(id, owner);
    }

    String publish(String id, long seq, String text, String stage) {
        return redis.execute(PUBLISH, List.of(key(id)), node, text == null ? "" : Long.toString(seq),
                Objects.toString(text, ""), Objects.toString(stage, ""));
    }

    void finish(String id, Owner owner) {
        if (owners.remove(id, owner)) safe(() -> redis.execute(MARK, List.of(key(id)), "done"));
    }

    private String partial(String id) {
        return (String) redis.opsForHash().get(key(id), "text");
    }

    void stop(String user, String id) {
        // Persist the cancellation first. The owner also checks PostgreSQL on every lease renewal.
        String text = null;
        try { text = partial(id); }
        catch (RuntimeException unavailable) { log.warn("Live snapshot unavailable on stop"); }
        if (tasks.cancel(user, id, text, List.of())) safe(() -> redis.execute(MARK, List.of(key(id)), "stop"));
    }

    private void leases() {
        var ids = Set.copyOf(owners.keySet());
        var live = tasks.renew(ids);
        for (String id : ids) {
            var owner = owners.get(id);
            if (!live.contains(id) && owner != null) owner.lost();
        }
        for (var task : tasks.abandoned()) {
            String id = task.getId();
            String text = null;
            try { text = partial(id); }
            catch (RuntimeException unavailable) { log.warn("Live snapshot unavailable during recovery"); }
            if (tasks.recoverAbandoned(task.getUserId(), id, text)) {
                safe(() -> traces.finishAbandoned(id));
                safe(() -> redis.execute(MARK, List.of(key(id)), "done"));
            }
        }
    }

    SseEmitter follow(String user, ChatTaskService.SnapshotView task, long timeout) {
        if (!readers.tryAcquire()) throw new ClientException("订阅人数过多，请稍后重试");
        var watcher = new Watcher(user, task, timeout);
        try {
            watcher.start();
            return watcher.emitter;
        } catch (RuntimeException error) {
            watcher.close();
            throw error;
        }
    }

    private final class Watcher {
        final String token = UUID.randomUUID().toString();
        final String user;
        final ChatTaskService.SnapshotView task;
        final SseEmitter emitter;
        final AtomicBoolean busy = new AtomicBoolean();
        final AtomicBoolean closed = new AtomicBoolean();
        volatile ScheduledFuture<?> future;
        String sequence = "new";
        List<?> initial;
        String stage = "";
        int polls;

        Watcher(String user, ChatTaskService.SnapshotView task, long timeout) {
            this.user = user;
            this.task = task;
            this.emitter = new SseEmitter(timeout);
        }

        void start() {
            // Order takeovers at admission, independent of writer queue scheduling.
            initial = redis.execute(POLL, List.of(key(task.taskId())), token, sequence);
            emitter.onCompletion(this::close);
            emitter.onTimeout(this::close);
            emitter.onError(e -> close());
            future = timer.scheduleWithFixedDelay(() -> {
                if (closed.get() || !busy.compareAndSet(false, true)) return;
                try { writers.execute(this::poll); }
                catch (RejectedExecutionException full) { close(); emitter.complete(); }
            }, 0, 200, TimeUnit.MILLISECONDS);
            if (closed.get()) future.cancel(false);
        }

        void poll() {
            try {
                if (closed.get()) return;
                List<?> result = initial != null ? initial : redis.execute(POLL, List.of(key(task.taskId())), token, sequence);
                initial = null;
                String state = (String) result.get(0);
                if ("replaced".equals(state)) {
                    emitter.send(SseEmitter.event().name(RagEvents.REPLACED).data(Map.of("taskId", task.taskId())));
                    close();
                    emitter.complete();
                    return;
                }
                if ("missing".equals(state) || "done".equals(state) || ++polls % 10 == 0) {
                    var current = tasks.snapshot(user, task.taskId());
                    if (!"RUNNING".equals(current.status())) {
                        close();
                        RagChatService.sendTerminal(emitter, current, "new".equals(sequence));
                        return;
                    }
                    if (result.size() == 1) return;
                }
                if ("new".equals(sequence))
                    emitter.send(SseEmitter.event().name(RagEvents.META)
                            .data(new RagEvents.Meta(task.conversationId(), task.taskId(), task.messageId())));
                if (!stage.equals(result.get(1))) {
                    stage = (String) result.get(1);
                    if (!stage.isEmpty()) emitter.send(SseEmitter.event().name(RagEvents.PROGRESS).data(new RagEvents.Progress(stage)));
                }
                if ("snapshot".equals(state)) {
                    sequence = (String) result.get(2);
                    emitter.send(SseEmitter.event().name(RagEvents.SNAPSHOT)
                            .data(new RagEvents.Snapshot(task.taskId(), (String) result.get(3), Long.parseLong(sequence))));
                } else if (polls % 25 == 0) emitter.send(SseEmitter.event().comment("keepalive"));
            } catch (IOException | RuntimeException error) {
                close();
                emitter.completeWithError(error);
            } finally { busy.set(false); }
        }

        void close() {
            if (!closed.compareAndSet(false, true)) return;
            if (future != null) future.cancel(false);
            readers.release();
        }
    }

    private void safe(Runnable work) {
        try { work.run(); }
        catch (RuntimeException e) { log.warn("Chat coordination failed ({})", e.getClass().getSimpleName()); }
    }

    @PreDestroy
    void shutdown() { timer.shutdownNow(); }
}
