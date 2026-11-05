package com.documind.console.controller;

import com.documind.foundation.exceptions.ClientException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Dashboard snapshots share one set of half-open window boundaries across all endpoints. */
@Slf4j
@Service
public class DashboardService {
    private static final String CACHE_PREFIX = "documind:dashboard:v1:";
    private static final Set<String> METRICS = Set.of("sessions", "messages", "activeUsers", "avgLatency", "quality");
    private static final Set<String> GRANULARITIES = Set.of("hour", "day");
    private static final String CONVERSATIONS = " FROM t_conversation c JOIN t_user u ON u.id=c.user_id AND u.deleted=0 WHERE c.deleted=0";
    private static final String MESSAGES = " FROM t_message m JOIN t_conversation c ON c.conversation_id=m.conversation_id AND c.user_id=m.user_id AND c.deleted=0 JOIN t_user u ON u.id=m.user_id AND u.deleted=0 WHERE m.deleted=0";
    private static final String TASKS = " FROM t_chat_task t JOIN t_conversation c ON c.conversation_id=t.conversation_id AND c.user_id=t.user_id AND c.deleted=0 JOIN t_user u ON u.id=t.user_id AND u.deleted=0 WHERE t.status IN ('SUCCESS','FAILED')";
    private static final String TASK_STATS = " count(*) AS n, count(*) FILTER (WHERE t.status='SUCCESS') AS successes,"
            + " count(*) FILTER (WHERE t.status='FAILED') AS failures,"
            + " avg(extract(epoch from (t.finished_at-t.create_time))*1000) AS avg_ms,"
            + " percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch from (t.finished_at-t.create_time))*1000) AS p95_ms,"
            + " count(*) FILTER (WHERE t.finished_at-t.create_time > interval '20 seconds') AS slow";

    private final JdbcTemplate jdbc;
    private final RedissonClient redis;
    private final ObjectMapper mapper;

    public DashboardService(JdbcTemplate jdbc, RedissonClient redis, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.mapper = mapper;
    }

    public Overview overview(String window) { return snapshot(window).overview(); }
    public Performance performance(String window) { return snapshot(window).performance(); }

    public Trends trends(String metric, String window, String granularity) {
        if (!METRICS.contains(metric) || !GRANULARITIES.contains(granularity)) throw new ClientException("趋势参数无效");
        return snapshot(window).trends().get(granularity + ":" + metric);
    }

    private synchronized Snapshot snapshot(String window) {
        Duration duration = switch (window) {
            case "24h" -> Duration.ofHours(24);
            case "7d" -> Duration.ofDays(7);
            case "30d" -> Duration.ofDays(30);
            default -> throw new ClientException("时间窗口无效");
        };
        String key = CACHE_PREFIX + window;
        try {
            RBucket<String> bucket = redis.getBucket(key, StringCodec.INSTANCE);
            String json = bucket.get();
            if (json != null) {
                Snapshot cached = mapper.readValue(json, Snapshot.class);
                if (cached != null) return cached;
            }
        } catch (Exception e) {
            log.warn("Dashboard cache read failed; querying database", e);
        }
        Snapshot fresh = generate(window, duration);
        try {
            redis.<String>getBucket(key, StringCodec.INSTANCE).set(mapper.writeValueAsString(fresh), 60, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("Dashboard cache write failed", e);
        }
        return fresh;
    }

    private Snapshot generate(String window, Duration duration) {
        ZoneId zone = ZoneId.systemDefault();
        LocalDateTime end = LocalDateTime.now(zone);
        LocalDateTime start = end.minus(duration);
        LocalDateTime previous = start.minus(duration);
        Timestamp e = Timestamp.valueOf(end), s = Timestamp.valueOf(start), p = Timestamp.valueOf(previous);

        Map<String, Kpi> kpis = new LinkedHashMap<>();
        kpis.put("totalUsers", cumulative(" FROM t_user u WHERE u.deleted=0", "u.create_time", s, e));
        kpis.put("activeUsers", period(MESSAGES + " AND m.role='user'", "m.create_time", "DISTINCT m.user_id", p, s, e));
        kpis.put("totalSessions", cumulative(CONVERSATIONS, "c.create_time", s, e));
        kpis.put("sessions24h", period(CONVERSATIONS, "c.create_time", "*", p, s, e));
        kpis.put("totalMessages", cumulative(MESSAGES, "m.create_time", s, e));
        kpis.put("messages24h", period(MESSAGES, "m.create_time", "*", p, s, e));
        kpis.put("totalKnowledgeBases", cumulative(" FROM t_knowledge_base k WHERE k.deleted=0", "k.create_time", s, e));
        kpis.put("totalDocuments", cumulative(" FROM t_knowledge_document d JOIN t_knowledge_base k ON k.id=d.kb_id AND k.deleted=0 WHERE d.deleted=0", "d.create_time", s, e));

        Stats stats = jdbc.queryForObject("SELECT " + TASK_STATS + TASKS + " AND t.finished_at>=? AND t.finished_at<?", this::stats, s, e);
        Map<String, Trends> trends = new LinkedHashMap<>();
        // Rolling buckets are anchored at the beginning of the same window, not calendar boundaries.
        for (String granularity : List.of("hour", "day")) {
            long seconds = granularity.equals("hour") ? 3600 : 86400;
            int count = (int) (duration.toSeconds() / seconds);
            List<Bucket> buckets = new ArrayList<>();
            for (int i = 0; i < count; i++) buckets.add(new Bucket());
            String indexC = "floor(extract(epoch from (c.create_time - ?::timestamp)) / ?)::int";
            jdbc.query("SELECT " + indexC + " AS bucket, count(*) AS n" + CONVERSATIONS + " AND c.create_time>=? AND c.create_time<? GROUP BY 1",
                    rs -> { buckets.get(rs.getInt("bucket")).sessions = rs.getLong("n"); }, s, seconds, s, e);
            String indexM = "floor(extract(epoch from (m.create_time - ?::timestamp)) / ?)::int";
            jdbc.query("SELECT " + indexM + " AS bucket, count(*) AS n, count(DISTINCT m.user_id) FILTER (WHERE m.role='user') AS active" + MESSAGES + " AND m.create_time>=? AND m.create_time<? GROUP BY 1",
                    rs -> { Bucket b = buckets.get(rs.getInt("bucket")); b.messages = rs.getLong("n"); b.active = rs.getLong("active"); }, s, seconds, s, e);
            String indexT = "floor(extract(epoch from (t.finished_at - ?::timestamp)) / ?)::int";
            jdbc.query("SELECT " + indexT + " AS bucket, " + TASK_STATS + TASKS + " AND t.finished_at>=? AND t.finished_at<? GROUP BY 1",
                    rs -> { buckets.get(rs.getInt("bucket")).stats = stats(rs, 0); }, s, seconds, s, e);
            Map<String, List<Point>> points = new LinkedHashMap<>();
            for (String name : List.of("sessions", "messages", "activeUsers", "avgLatency", "error", "slow")) points.put(name, new ArrayList<>());
            for (int i = 0; i < count; i++) {
                Bucket b = buckets.get(i);
                long ts = start.plusSeconds(i * seconds).atZone(zone).toInstant().toEpochMilli();
                points.get("sessions").add(new Point(ts, (double) b.sessions));
                points.get("messages").add(new Point(ts, (double) b.messages));
                points.get("activeUsers").add(new Point(ts, (double) b.active));
                // Missing measurements are gaps, not zero-valued samples.
                Stats sample = b.stats;
                points.get("avgLatency").add(new Point(ts, sample == null ? null : sample.avg()));
                points.get("error").add(new Point(ts, sample == null ? null : percent(sample.failures(), sample.n())));
                points.get("slow").add(new Point(ts, sample == null ? null : percent(sample.slow(), sample.n())));
            }
            for (String metric : List.of("sessions", "messages", "activeUsers", "avgLatency")) {
                trends.put(granularity + ":" + metric, new Trends(metric, window, granularity, List.of(new Series(metric, points.get(metric)))));
            }
            trends.put(granularity + ":quality", new Trends("quality", window, granularity,
                    List.of(new Series("error", points.get("error")), new Series("slow", points.get("slow")))));
        }
        long updatedAt = System.currentTimeMillis();
        Overview overview = new Overview(window, window, updatedAt, kpis);
        Performance performance = new Performance(window, stats.avg(), stats.p95(), percent(stats.successes(), stats.n()),
                percent(stats.failures(), stats.n()), null, percent(stats.slow(), stats.n()), updatedAt);
        return new Snapshot(overview, performance, trends);
    }

    private Kpi cumulative(String from, String time, Timestamp start, Timestamp end) {
        long current = jdbc.queryForObject("SELECT count(*)" + from + " AND " + time + "<?", Long.class, end);
        long previous = jdbc.queryForObject("SELECT count(*)" + from + " AND " + time + "<?", Long.class, start);
        return kpi(current, previous);
    }

    private Kpi period(String from, String time, String count, Timestamp previous, Timestamp start, Timestamp end) {
        long current = jdbc.queryForObject("SELECT count(" + count + ")" + from + " AND " + time + ">=? AND " + time + "<?", Long.class, start, end);
        long prior = jdbc.queryForObject("SELECT count(" + count + ")" + from + " AND " + time + ">=? AND " + time + "<?", Long.class, previous, start);
        return kpi(current, prior);
    }

    private static Kpi kpi(long value, long previous) {
        return new Kpi(value, value - previous, previous == 0 ? null : (value - previous) * 100.0 / previous);
    }

    private Stats stats(ResultSet rs, int row) throws SQLException {
        Number avg = (Number) rs.getObject("avg_ms");
        Number p95 = (Number) rs.getObject("p95_ms");
        return new Stats(rs.getLong("n"), rs.getLong("successes"), rs.getLong("failures"),
                avg == null ? null : avg.doubleValue(), p95 == null ? null : p95.doubleValue(), rs.getLong("slow"));
    }

    private static Double percent(long numerator, long denominator) {
        return denominator == 0 ? null : numerator * 100.0 / denominator;
    }

    private static class Bucket { long sessions; long messages; long active; Stats stats; }
    private record Stats(long n, long successes, long failures, Double avg, Double p95, long slow) { }
    public record Kpi(long value, long delta, Double deltaPct) { }
    public record Overview(String window, String compareWindow, long updatedAt, Map<String, Kpi> kpis) { }
    public record Performance(String window, Double avgLatencyMs, Double p95LatencyMs, Double successRate,
                              Double errorRate, Double noDocRate, Double slowRate, long updatedAt) { }
    public record Point(long ts, Double value) { }
    public record Series(String name, List<Point> data) { }
    public record Trends(String metric, String window, String granularity, List<Series> series) { }
    public record Snapshot(Overview overview, Performance performance, Map<String, Trends> trends) { }
}
