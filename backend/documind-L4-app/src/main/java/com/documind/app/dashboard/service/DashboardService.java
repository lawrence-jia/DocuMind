package com.documind.app.dashboard.service;

import com.documind.app.dashboard.dao.mapper.DashboardStatsMapper;
import com.documind.foundation.database.PageResult;
import com.documind.app.dashboard.dao.mapper.DashboardStatsMapper.CountPair;
import com.documind.app.dashboard.dao.mapper.DashboardStatsMapper.FeedbackRow;
import com.documind.app.dashboard.dao.mapper.DashboardStatsMapper.TaskBucket;
import com.documind.app.dashboard.dao.mapper.DashboardStatsMapper.Window;
import com.documind.foundation.exceptions.ClientException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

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

    private final DashboardStatsMapper statsMapper;
    private final RedissonClient redis;
    private final ObjectMapper mapper;

    public DashboardService(DashboardStatsMapper statsMapper, RedissonClient redis, ObjectMapper mapper) {
        this.statsMapper = statsMapper;
        this.redis = redis;
        this.mapper = mapper;
    }

    public Overview overview(String window) { return snapshot(window).overview(); }
    public Performance performance(String window) { return snapshot(window).performance(); }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Feedback feedback(int current, int size) {
        var counts = statsMapper.countFeedback();
        long total = counts.likes() + counts.dislikes();
        long pageSize = Math.max(1L, Math.min(size, 100L));
        long pages = total == 0L ? 0L : (total + pageSize - 1L) / pageSize;
        long targetPage = Math.min(Math.max(1L, current), Math.max(1L, pages));
        List<FeedbackRow> records = total > 0
                ? statsMapper.selectFeedback((targetPage - 1L) * pageSize, pageSize)
                : List.of();
        return new Feedback(
                counts.likes(),
                counts.dislikes(),
                percent(counts.likes(), total),
                PageResult.of(records, total, targetPage, pageSize));
    }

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
        Window bounds = new Window(Timestamp.valueOf(start.minus(duration)), Timestamp.valueOf(start), Timestamp.valueOf(end));

        Map<String, Kpi> kpis = new LinkedHashMap<>();
        kpis.put("totalUsers", kpi(statsMapper.countUsers(bounds)));
        kpis.put("activeUsers", kpi(statsMapper.countActiveUsers(bounds)));
        kpis.put("totalSessions", kpi(statsMapper.countSessions(bounds)));
        kpis.put("sessions24h", kpi(statsMapper.countPeriodSessions(bounds)));
        kpis.put("totalMessages", kpi(statsMapper.countMessages(bounds)));
        kpis.put("messages24h", kpi(statsMapper.countPeriodMessages(bounds)));
        kpis.put("totalKnowledgeBases", kpi(statsMapper.countKnowledgeBases(bounds)));
        kpis.put("totalDocuments", kpi(statsMapper.countDocuments(bounds)));

        var stats = statsMapper.selectTaskStats(bounds);
        Map<String, Trends> trends = new LinkedHashMap<>();
        // Rolling buckets are anchored at the beginning of the same window, not calendar boundaries.
        for (String granularity : List.of("hour", "day")) {
            long seconds = granularity.equals("hour") ? 3600 : 86400;
            int count = (int) (duration.toSeconds() / seconds);
            List<Bucket> buckets = new ArrayList<>();
            for (int i = 0; i < count; i++) buckets.add(new Bucket());
            for (var row : statsMapper.selectSessionBuckets(bounds, seconds)) {
                buckets.get(row.bucket()).sessions = row.sessions();
            }
            for (var row : statsMapper.selectMessageBuckets(bounds, seconds)) {
                Bucket bucket = buckets.get(row.bucket());
                bucket.messages = row.messages();
                bucket.active = row.activeUsers();
            }
            for (var row : statsMapper.selectTaskBuckets(bounds, seconds)) {
                buckets.get(row.bucket()).tasks = row;
            }
            Map<String, List<Point>> points = new LinkedHashMap<>();
            for (String name : List.of("sessions", "messages", "activeUsers", "avgLatency", "error", "slow")) points.put(name, new ArrayList<>());
            for (int i = 0; i < count; i++) {
                Bucket b = buckets.get(i);
                long ts = start.plusSeconds(i * seconds).atZone(zone).toInstant().toEpochMilli();
                points.get("sessions").add(new Point(ts, (double) b.sessions));
                points.get("messages").add(new Point(ts, (double) b.messages));
                points.get("activeUsers").add(new Point(ts, (double) b.active));
                // Missing measurements are gaps, not zero-valued samples.
                TaskBucket sample = b.tasks;
                points.get("avgLatency").add(new Point(ts, sample == null ? null : sample.avgMs()));
                points.get("error").add(new Point(ts, sample == null ? null : percent(sample.failures(), sample.total())));
                points.get("slow").add(new Point(ts, sample == null ? null : percent(sample.slow(), sample.total())));
            }
            for (String metric : List.of("sessions", "messages", "activeUsers", "avgLatency")) {
                trends.put(granularity + ":" + metric, new Trends(metric, window, granularity, List.of(new Series(metric, points.get(metric)))));
            }
            trends.put(granularity + ":quality", new Trends("quality", window, granularity,
                    List.of(new Series("error", points.get("error")), new Series("slow", points.get("slow")))));
        }
        long updatedAt = System.currentTimeMillis();
        Overview overview = new Overview(window, window, updatedAt, kpis);
        Performance performance = new Performance(window, stats.avgMs(), stats.p95Ms(), percent(stats.successes(), stats.total()),
                percent(stats.failures(), stats.total()), null, percent(stats.slow(), stats.total()), updatedAt);
        return new Snapshot(overview, performance, trends);
    }

    private static Kpi kpi(CountPair counts) {
        long value = counts.currentCount();
        long previous = counts.previousCount();
        return new Kpi(value, value - previous, previous == 0 ? null : (value - previous) * 100.0 / previous);
    }

    private static Double percent(long numerator, long denominator) {
        return denominator == 0 ? null : numerator * 100.0 / denominator;
    }

    private static class Bucket { long sessions; long messages; long active; TaskBucket tasks; }
    public record Kpi(long value, long delta, Double deltaPct) { }
    public record Overview(String window, String compareWindow, long updatedAt, Map<String, Kpi> kpis) { }
    public record Feedback(long likes, long dislikes, Double approvalRate, PageResult<FeedbackRow> page) { }
    public record Performance(String window, Double avgLatencyMs, Double p95LatencyMs, Double successRate,
                              Double errorRate, Double noDocRate, Double slowRate, long updatedAt) { }
    public record Point(long ts, Double value) { }
    public record Series(String name, List<Point> data) { }
    public record Trends(String metric, String window, String granularity, List<Series> series) { }
    public record Snapshot(Overview overview, Performance performance, Map<String, Trends> trends) { }
}
