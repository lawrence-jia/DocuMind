package com.documind.rag;

import com.documind.rag.history.RagHistoryStore;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DOCUMIND_TEST_JDBC_URL", matches = ".+")
class RagHistoryStoreIntegrationTest {
    final String schema = "rag_history_" + UUID.randomUUID().toString().replace("-", "");
    JdbcTemplate admin, jdbc;
    RagHistoryStore store;
    String migration;

    @BeforeEach void setup() throws Exception {
        String url = System.getenv("DOCUMIND_TEST_JDBC_URL");
        String user = System.getenv().getOrDefault("DOCUMIND_TEST_DB_USER", "postgres");
        String password = System.getenv().getOrDefault("DOCUMIND_TEST_DB_PASSWORD", "postgres");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        admin.execute("CREATE SCHEMA " + schema);
        var source = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema + ",public", user, password);
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE t_conversation(id text PRIMARY KEY,conversation_id text,user_id text,deleted int DEFAULT 0)");
        jdbc.execute("CREATE TABLE t_message(id text PRIMARY KEY,conversation_id text,user_id text,role text,content text,deleted int DEFAULT 0)");
        jdbc.execute("CREATE TABLE t_chat_task(id text PRIMARY KEY,user_id text,conversation_id text,user_message_id text,assistant_message_id text,status text,create_time timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        jdbc.execute("CREATE TABLE t_conversation_summary(id text PRIMARY KEY,conversation_id varchar(20) NOT NULL,user_id varchar(20) NOT NULL,last_message_id varchar(20) NOT NULL,content text NOT NULL,create_time timestamp DEFAULT CURRENT_TIMESTAMP,update_time timestamp DEFAULT CURRENT_TIMESTAMP,deleted smallint NOT NULL DEFAULT 0)");
        migration = Files.readString(Path.of(System.getProperty("basedir")).resolve("../../docs/database/migrations/20261105_rag_history.sql").normalize());
        jdbc.execute(migration);
        jdbc.execute(migration);
        jdbc.execute("INSERT INTO t_conversation(id,conversation_id,user_id) VALUES ('c','c','alice'),('d','d','bob')");
        for (int i = 1; i <= 7; i++) addTask("alice", "c", "0" + i, i == 6 ? "FAILED" : i == 7 ? "RUNNING" : "SUCCESS");
        addTask("bob", "d", "b1", "SUCCESS");
        store = new RagHistoryStore(jdbc, new DataSourceTransactionManager(source));
    }

    void addTask(String user, String conversation, String task, String status) {
        jdbc.update("INSERT INTO t_message(id,conversation_id,user_id,role,content) VALUES (?,?,?,?,?),(?,?,?,?,?)",
                task + "q", conversation, user, "user", "question-" + task,
                task + "a", conversation, user, "assistant", "answer-" + task);
        jdbc.update("INSERT INTO t_chat_task(id,user_id,conversation_id,user_message_id,assistant_message_id,status,create_time) VALUES (?,?,?,?,?,?,timestamp '2026-01-01 00:00:00')",
                task, user, conversation, task + "q", task + "a", status);
    }

    @AfterEach void cleanup() { if (admin != null) admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"); }

    @Test void boundedHistoryAndWatermarkExcludeFailedAndOtherUsers() {
        var before = store.load("alice", "c", "07", 2);
        assertEquals(List.of("04", "05"), before.turns().stream().map(RagHistoryStore.Turn::taskId).toList());
        assertEquals(List.of("01", "02"), before.olderTurns().stream().map(RagHistoryStore.Turn::taskId).toList());
        assertTrue(before.hasMoreOlder());
        assertTrue(store.saveSummary("alice", "c", "07", 0, "02", "摘要"));
        var after = store.load("alice", "c", "07", 2);
        assertEquals("02", after.summary().throughTaskId());
        assertEquals(List.of("03"), after.olderTurns().stream().map(RagHistoryStore.Turn::taskId).toList());
        assertEquals(List.of("04", "05"), after.turns().stream().map(RagHistoryStore.Turn::taskId).toList());
        assertFalse(after.hasMoreOlder());
        assertThrows(RuntimeException.class, () -> store.load("bob", "c", "07", 2));
    }

    @Test void deletedMessageIsExcludedFromCompleteTurns() {
        jdbc.execute("UPDATE t_message SET deleted=1 WHERE id='04a'");
        var history = store.load("alice", "c", "07", 10);
        assertEquals(List.of("01", "02", "03", "05"), history.turns().stream().map(RagHistoryStore.Turn::taskId).toList());
    }

    @Test void competingSummaryWritersPublishOnlyOneVersion() throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        try {
            var first = pool.submit(() -> { start.await(); return store.saveSummary("alice", "c", "07", 0, "02", "first"); });
            var second = pool.submit(() -> { start.await(); return store.saveSummary("alice", "c", "07", 0, "03", "second"); });
            start.countDown();
            assertNotEquals(first.get(10, java.util.concurrent.TimeUnit.SECONDS), second.get(10, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM t_conversation_summary WHERE deleted=0", Integer.class));
        } finally { pool.shutdownNow(); }
    }

    @Test void staleWatermarksAndDeletedConversationCannotOverwriteSummary() {
        assertTrue(store.saveSummary("alice", "c", "07", 0, "02", "摘要1"));
        assertFalse(store.saveSummary("alice", "c", "07", 0, "03", "过期"));
        assertFalse(store.saveSummary("alice", "c", "07", 1, "01", "倒退"));
        assertFalse(store.saveSummary("alice", "c", "07", 1, "06", "失败轮次"));
        assertTrue(store.saveSummary("alice", "c", "07", 1, "03", "摘要2"));
        jdbc.execute("UPDATE t_conversation SET deleted=1 WHERE id='c'");
        assertFalse(store.saveSummary("alice", "c", "07", 2, "04", "迟到"));
        assertEquals("摘要2", jdbc.queryForObject("SELECT content FROM t_conversation_summary", String.class));
    }
}
