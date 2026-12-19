package com.documind.agent;

import cn.hutool.crypto.digest.DigestUtil;
import com.documind.rag.service.AgentChat.Turn;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.hook.ExecutionContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

/** Callbacks can land on any replica. Never revive an expired/cancelled task or overwrite a newer step. */
final class AgentStore {
    private static final Duration SESSION_TTL = Duration.ofDays(30);
    private static final DefaultRedisScript<Long> REPLACE = new DefaultRedisScript<>("""
            if redis.call('get',KEYS[1]) ~= ARGV[1] then return 0 end
            redis.call('set',KEYS[1],ARGV[2],'KEEPTTL')
            return 1
            """, Long.class);
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final String agent;
    private final String prefix;

    AgentStore(StringRedisTemplate redis, ObjectMapper json, String agent) {
        this.redis = redis;
        this.json = json;
        this.agent = agent;
        prefix = "documind:agent:" + agent + ":";
    }

    String session(Turn turn, Supplier<String> create) {
        String key = prefix + "conversation:" + DigestUtil.sha256Hex(turn.userId() + "\n" + turn.conversationId());
        var values = redis.opsForValue();
        String session = values.getAndExpire(key, SESSION_TTL);
        if (session != null) return session;
        String id = create.get();
        if (Boolean.TRUE.equals(values.setIfAbsent(key, id, SESSION_TTL))) return id;
        return java.util.Objects.requireNonNull(values.get(key));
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
        var task = load(ctx.getRequestId().replaceFirst("-final$", ""));
        if (!agent.equals(ctx.getAgentId()) || !task.turn.userId().equals(ctx.getUserId())
                || !task.session.equals(ctx.getSessionId()) || !task.requestId().equals(ctx.getRequestId())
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
