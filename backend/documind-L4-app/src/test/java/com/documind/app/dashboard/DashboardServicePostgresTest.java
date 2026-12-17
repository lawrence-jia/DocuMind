package com.documind.app.dashboard;

import com.documind.app.dashboard.dao.mapper.DashboardStatsMapper;
import com.documind.app.dashboard.service.DashboardService;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.jooq.SQLDialect;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.Redisson;
import org.redisson.api.RBucket;
import org.redisson.config.Config;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "DOCUMIND_TEST_JDBC_URL", matches = ".+")
class DashboardServicePostgresTest {
    private final String schema = "dashboard_" + UUID.randomUUID().toString().replace("-", "");
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private RBucket<String> bucket;
    private DashboardService service;
    private DashboardStatsMapper stats;
    private final AtomicReference<String> cached = new AtomicReference<>();

    @BeforeEach void setup() throws Exception {
        String url = System.getenv("DOCUMIND_TEST_JDBC_URL");
        String user = System.getenv().getOrDefault("DOCUMIND_TEST_DB_USER", "postgres");
        String password = System.getenv().getOrDefault("DOCUMIND_TEST_DB_PASSWORD", "postgres");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        admin.execute("CREATE SCHEMA " + schema);
        jdbc = new JdbcTemplate(new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, user, password));
        jdbc.execute("CREATE TABLE t_user (id varchar PRIMARY KEY, create_time timestamp, deleted smallint)");
        jdbc.execute("CREATE TABLE t_conversation (conversation_id varchar, user_id varchar, create_time timestamp, deleted smallint)");
        jdbc.execute("CREATE TABLE t_message (conversation_id varchar, user_id varchar, role varchar, create_time timestamp, deleted smallint, id varchar)");
        jdbc.execute("CREATE TABLE t_chat_task (conversation_id varchar, user_id varchar, status varchar, create_time timestamp, finished_at timestamp)");
        jdbc.execute("CREATE TABLE t_knowledge_base (id varchar PRIMARY KEY, create_time timestamp, deleted smallint)");
        jdbc.execute("CREATE TABLE t_knowledge_document (kb_id varchar, create_time timestamp, deleted smallint)");
        RedissonClient redis = mock(RedissonClient.class);
        @SuppressWarnings("unchecked") RBucket<String> mocked = mock(RBucket.class);
        bucket = mocked;
        when(redis.<String>getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(bucket);
        when(bucket.get()).thenAnswer(inv -> cached.get());
        doAnswer(inv -> { cached.set(inv.getArgument(0)); return null; }).when(bucket).set(anyString(), eq(60L), eq(TimeUnit.SECONDS));
        stats = new DashboardStatsMapper(DSL.using(
                new TransactionAwareDataSourceProxy(jdbc.getDataSource()),
                SQLDialect.POSTGRES,
                new Settings().withRenderSchema(false)));
        service = new DashboardService(stats, redis, new ObjectMapper());
    }

    @AfterEach void cleanup() {
        if (admin != null) admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    @Test void aggregatesSoftDeletesTasksAndRollingBuckets() {
        LocalDateTime now = LocalDateTime.now();
        Timestamp recent = Timestamp.valueOf(now.minusHours(2));
        Timestamp prior = Timestamp.valueOf(now.minusHours(26));
        Timestamp finish = Timestamp.valueOf(now.minusHours(1));
        Timestamp fast = Timestamp.valueOf(now.minusHours(1).minusSeconds(10));
        Timestamp slow = Timestamp.valueOf(now.minusHours(1).minusSeconds(30));
        jdbc.update("INSERT INTO t_user VALUES ('u',?,0),('deleted',?,1)", prior, prior);
        jdbc.update("INSERT INTO t_conversation VALUES ('c','u',?,0),('old','u',?,0),('gone','u',?,1),('dc','deleted',?,0)", recent, prior, recent, recent);
        jdbc.update("INSERT INTO t_message VALUES ('c','u','user',?,0),('c','u','assistant',?,0),('c','u','user',?,1),('gone','u','user',?,0),('dc','deleted','user',?,0),('old','u','user',?,0)", recent, recent, recent, recent, recent, prior);
        jdbc.update("INSERT INTO t_chat_task VALUES ('c','u','SUCCESS',?,?),('c','u','FAILED',?,?),('c','u','CANCELLED',?,?),('gone','u','FAILED',?,?)", fast, finish, slow, finish, slow, finish, slow, finish);
        jdbc.update("INSERT INTO t_knowledge_base VALUES ('kb',?,0),('deleted',?,1)", recent, recent);
        jdbc.update("INSERT INTO t_knowledge_document VALUES ('kb',?,0),('kb',?,1),('deleted',?,0)", recent, recent, recent);
        var overview = service.overview("24h");
        assertEquals(1, overview.kpis().get("totalUsers").value());
        assertEquals(1, overview.kpis().get("activeUsers").value());
        assertEquals(2, overview.kpis().get("totalSessions").value());
        assertEquals(1, overview.kpis().get("sessions24h").value());
        assertEquals(2, overview.kpis().get("messages24h").value());
        assertEquals(100.0, overview.kpis().get("messages24h").deltaPct());
        assertEquals(1, overview.kpis().get("totalKnowledgeBases").value());
        assertEquals(1, overview.kpis().get("totalDocuments").value());
        var performance = service.performance("24h");
        assertEquals(20000.0, performance.avgLatencyMs());
        assertEquals(29000.0, performance.p95LatencyMs());
        assertEquals(50.0, performance.errorRate());
        assertEquals(50.0, performance.slowRate());
        assertNull(performance.noDocRate());
        assertEquals(overview.updatedAt(), performance.updatedAt());
        var sessions = service.trends("sessions", "24h", "hour").series().get(0).data();
        assertEquals(24, sessions.size());
        assertEquals(1.0, sessions.stream().mapToDouble(DashboardService.Point::value).sum());
        var latency = service.trends("avgLatency", "24h", "hour").series().get(0).data();
        assertEquals(23, latency.stream().filter(point -> point.value() == null).count());
        assertEquals(2, service.trends("quality", "24h", "day").series().size());
        verify(bucket, times(1)).set(anyString(), eq(60L), eq(TimeUnit.SECONDS));
    }

    @Test void feedbackCountsOnlyActiveVotesAndPagesNewestFirst() {
        jdbc.execute("INSERT INTO t_user VALUES ('u', CURRENT_TIMESTAMP, 0)");
        jdbc.execute("INSERT INTO t_conversation VALUES ('c', 'u', CURRENT_TIMESTAMP, 0)");
        jdbc.execute("""
                INSERT INTO t_message (id, conversation_id, user_id, role, deleted)
                VALUES ('later','c','u','assistant',0), ('earlier','c','u','assistant',0),
                       ('cancelled','c','u','assistant',0), ('deleted','c','u','assistant',1)
                """);
        jdbc.execute("""
                CREATE TABLE t_message_feedback (id varchar PRIMARY KEY, message_id varchar,
                    conversation_id varchar, user_id varchar, vote smallint, update_time timestamp, deleted smallint)
                """);
        jdbc.execute("""
                INSERT INTO t_message_feedback VALUES
                  ('f1','later','c','u',1,CURRENT_TIMESTAMP,0),
                  ('f2','earlier','c','u',-1,CURRENT_TIMESTAMP-interval '1 hour',0),
                  ('f3','cancelled','c','u',1,CURRENT_TIMESTAMP,1),
                  ('f4','deleted','c','u',-1,CURRENT_TIMESTAMP,0)
                """);

        var first = service.feedback(1, 1);
        assertEquals(1, first.likes());
        assertEquals(1, first.dislikes());
        assertEquals(50.0, first.approvalRate());
        assertEquals(2, first.page().getPages());
        assertEquals("later", first.page().getRecords().get(0).messageId());
        assertEquals("earlier", service.feedback(2, 1).page().getRecords().get(0).messageId());

        jdbc.update("UPDATE t_message_feedback SET deleted=1 WHERE id='f1'");
        var updated = service.feedback(2, 1);
        assertEquals(0, updated.likes());
        assertEquals(1, updated.page().getCurrent());
        assertEquals("earlier", updated.page().getRecords().get(0).messageId());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DOCUMIND_TEST_REDIS_URL", matches = ".+")
    void realRedisStoresAndReusesSnapshotWithTtl() {
        Config config = new Config();
        var server = config.useSingleServer().setAddress(System.getenv("DOCUMIND_TEST_REDIS_URL"));
        String password = System.getenv("DOCUMIND_TEST_REDIS_PASSWORD");
        if (password != null && !password.isBlank()) server.setPassword(password);
        RedissonClient real = Redisson.create(config);
        String key = "documind:dashboard:test:" + UUID.randomUUID();
        RBucket<String> realBucket = real.getBucket(key, StringCodec.INSTANCE);
        try {
            RedissonClient adapter = mock(RedissonClient.class);
            when(adapter.<String>getBucket(anyString(), eq(StringCodec.INSTANCE))).thenReturn(realBucket);
            DashboardService realCacheService = new DashboardService(stats, adapter, new ObjectMapper());
            var first = realCacheService.overview("24h");
            assertNotNull(realBucket.get());
            assertTrue(realBucket.remainTimeToLive() > 0 && realBucket.remainTimeToLive() <= 60000);
            jdbc.update("INSERT INTO t_user VALUES ('after-cache',?,0)", Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)));
            var second = realCacheService.overview("24h");
            assertEquals(first.updatedAt(), second.updatedAt());
            assertEquals(0, second.kpis().get("totalUsers").value());
        } finally {
            realBucket.delete();
            real.shutdown();
        }
    }

    @Test void cacheFailureFallsBackAndEmptySamplesRemainNull() {
        when(bucket.get()).thenThrow(new IllegalStateException("redis unavailable"));
        var overview = service.overview("24h");
        assertNull(overview.kpis().get("totalUsers").deltaPct());
        assertNull(service.performance("24h").avgLatencyMs());
        assertNull(service.performance("24h").errorRate());
        assertTrue(service.trends("quality", "24h", "day").series().get(0).data().stream().allMatch(p -> p.value() == null));
    }
}
