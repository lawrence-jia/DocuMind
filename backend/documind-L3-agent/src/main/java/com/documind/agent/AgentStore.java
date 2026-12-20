package com.documind.agent;

import com.documind.rag.service.AgentChat.Turn;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.hook.ExecutionContext;
import org.jooq.DSLContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

import static com.documind.jooq.Tables.T_CONVERSATION;

/** Callbacks can land on any replica. Never revive an expired/cancelled task or overwrite a newer step. */
final class AgentStore {
    private static final DefaultRedisScript<Long> REPLACE = new DefaultRedisScript<>("""
            if redis.call('get',KEYS[1]) ~= ARGV[1] then return 0 end
            redis.call('set',KEYS[1],ARGV[2],'KEEPTTL')
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> RELEASE_LOCK = new DefaultRedisScript<>("""
            if redis.call('get',KEYS[1]) == ARGV[1] then return redis.call('del',KEYS[1]) else return 0 end
            """, Long.class);
    private final DSLContext db;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final String agent;
    private final String prefix;

    AgentStore(DSLContext db, StringRedisTemplate redis, ObjectMapper json, String agent) {
        this.db = db;
        this.redis = redis;
        this.json = json;
        this.agent = agent;
        prefix = "documind:agent:" + agent + ":";
    }

    String session(Turn turn, Supplier<String> create) {
        var c = T_CONVERSATION;
        var owned = c.USER_ID.eq(turn.userId()).and(c.CONVERSATION_ID.eq(turn.conversationId()))
                .and(c.DELETED.eq((short) 0));
        var binding = db.select(c.AGENT_ID, c.AGENT_SESSION_ID).from(c).where(owned).fetchSingle();
        if (agent.equals(binding.value1())) return binding.value2();

        String lockKey = sessionLockKey(turn);
        String token = java.util.UUID.randomUUID().toString();
        long deadline = System.currentTimeMillis() + 5_000L;
        boolean locked = false;
        try {
            while (!(locked = Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(
                    lockKey, token, Duration.ofSeconds(10))))) {
                if (System.currentTimeMillis() >= deadline)
                    throw new CancellationException("会话初始化等待超时");
                try { Thread.sleep(25L); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException("会话初始化已取消");
                }
            }
            // Re-read after acquiring the lock so concurrent first requests reuse the winner's session.
            binding = db.select(c.AGENT_ID, c.AGENT_SESSION_ID).from(c).where(owned).fetchSingle();
            if (agent.equals(binding.value1())) return binding.value2();
            String id = create.get();
            int changed = db.update(c).set(c.AGENT_ID, agent).set(c.AGENT_SESSION_ID, id)
                    .where(owned).and(c.AGENT_ID.isNotDistinctFrom(binding.value1())).execute();
            if (changed != 1) throw new CancellationException("会话已变更");
            return id;
        } finally {
            if (locked) redis.execute(RELEASE_LOCK, List.of(lockKey), token);
        }
    }

    void open(AgentTask task) {
        long remaining = task.turn.deadline() - System.currentTimeMillis();
        if (remaining <= 0) throw new CancellationException();
        String raw = encode(task);
        if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key(task.turn.taskId()), raw, Duration.ofMillis(remaining))))
            throw new IllegalStateException("推理任务已存在");
        task.previous = raw;
    }

    AgentTask forHook(ExecutionContext ctx, boolean start) {
        var task = load(ctx.getRequestId());
        if (!agent.equals(ctx.getAgentId()) || !task.turn.userId().equals(ctx.getUserId())
                || !task.session.equals(ctx.getSessionId())
                || ctx.getRunId().isBlank() || task.approved != null
                || (start ? task.run != null : !ctx.getRunId().equals(task.run)))
            throw new IllegalStateException("推理上下文不匹配");
        return task;
    }

    AgentTask load(String id) {
        String raw = redis.opsForValue().get(key(id));
        if (raw == null) throw new CancellationException("推理任务已结束");
        try {
            var task = json.readValue(raw, AgentTask.class);
            if (!task.turn.taskId().equals(id) || task.turn.deadline() <= System.currentTimeMillis())
                throw new CancellationException();
            task.previous = raw;
            return task;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("推理上下文无效", e);
        }
    }

    void save(AgentTask task) {
        String raw = encode(task);
        if (!Long.valueOf(1).equals(redis.execute(REPLACE, List.of(key(task.turn.taskId())), task.previous, raw)))
            throw new CancellationException("推理任务已变更");
        task.previous = raw;
    }

    void close(String taskId) { redis.delete(key(taskId)); }

    private String key(String taskId) { return prefix + "task:" + taskId; }
    private String sessionLockKey(Turn turn) {
        return prefix + "session-lock:" + turn.userId() + ":" + turn.conversationId();
    }

    private String encode(AgentTask task) {
        try {
            String raw = json.writeValueAsString(task);
            if (raw.length() > 2_000_000) throw new IllegalStateException("推理上下文过大");
            return raw;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法保存推理上下文", e);
        }
    }
}
