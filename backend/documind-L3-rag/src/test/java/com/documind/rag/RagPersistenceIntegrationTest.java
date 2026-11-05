package com.documind.rag;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisXMLLanguageDriver;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.controller.dto.RagChatRequest;
import com.documind.rag.dao.mapper.*;
import com.documind.rag.prompt.RagCitation;
import com.documind.rag.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.mockito.AdditionalAnswers;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "DOCUMIND_TEST_JDBC_URL", matches = ".+")
class RagPersistenceIntegrationTest {
    final String schema = "rag_persistence_" + UUID.randomUUID().toString().replace("-", "");
    final ObjectMapper json = new ObjectMapper();
    final KnowledgeBaseCatalog catalog = mock(KnowledgeBaseCatalog.class);
    JdbcTemplate admin, jdbc;
    DataSourceTransactionManager transactions;
    ValidatorFactory validators;
    ChatTaskService tasks;
    ConversationService conversations;
    ConversationMapper conversationMapper;
    ChatMessageMapper messageMapper;
    ChatTaskMapper taskMapper;
    String schemaSql, migrationSql, url, username, password;

    @BeforeAll void setup() throws Exception {
        url = System.getenv("DOCUMIND_TEST_JDBC_URL");
        username = System.getenv().getOrDefault("DOCUMIND_TEST_DB_USER", "postgres");
        password = System.getenv().getOrDefault("DOCUMIND_TEST_DB_PASSWORD", "postgres");
        Path database = Path.of(System.getProperty("basedir")).resolve("../../docs/database").normalize();
        schemaSql = Files.readString(database.resolve("schema_pg.sql"));
        migrationSql = Files.readString(database.resolve("migrations/20261103_rag_conversations.sql"));
        admin = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
        admin.execute("CREATE SCHEMA " + schema);
        try {
            var source = source(schema);
            jdbc = new JdbcTemplate(source);
            createLegacyTables(jdbc);
            jdbc.execute(migrationSql);
            jdbc.execute(Files.readString(database.resolve("migrations/20261105_rag_history.sql")));
            transactions = new DataSourceTransactionManager(source);
            var configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            configuration.setDefaultScriptingLanguage(MybatisXMLLanguageDriver.class);
            var global = new GlobalConfig();
            global.setDbConfig(new GlobalConfig.DbConfig());
            GlobalConfigUtils.setGlobalConfig(configuration, global);
            configuration.addMapper(ConversationMapper.class);
            configuration.addMapper(ChatMessageMapper.class);
            configuration.addMapper(ChatTaskMapper.class);
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(source);
            factory.setConfiguration(configuration);
            factory.setGlobalConfig(global);
            var session = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
            conversationMapper = session.getMapper(ConversationMapper.class);
            messageMapper = session.getMapper(ChatMessageMapper.class);
            taskMapper = session.getMapper(ChatTaskMapper.class);
            validators = Validation.buildDefaultValidatorFactory();
            tasks = proxy(new ChatTaskService(conversationMapper, messageMapper, taskMapper, catalog,
                    new RagChatProperties(), json, validators.getValidator(), transactions));
            conversations = proxy(new ConversationService(conversationMapper, messageMapper, taskMapper, json));
        } catch (Exception failure) {
            admin.execute("DROP SCHEMA " + schema + " CASCADE");
            throw failure;
        }
    }

    @BeforeEach void resetDatabase() {
        jdbc.execute("ALTER TABLE t_message DROP CONSTRAINT IF EXISTS reject_question");
        jdbc.execute("ALTER TABLE t_message DROP CONSTRAINT IF EXISTS reject_answer");
        jdbc.execute("TRUNCATE t_chat_task,t_message_feedback,t_message,t_conversation_summary,t_conversation,t_query_term_mapping");
        reset(catalog);
        when(catalog.requireReady(anyString())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "目录检查不能持有登记事务");
            return new KnowledgeBaseCatalog.Scope(call.getArgument(0), "共享库", "space", "embedding");
        });
    }

    @AfterAll void cleanup() {
        if (validators != null) validators.close();
        if (admin != null) admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    @SuppressWarnings("unchecked")
    <T> T proxy(T target) {
        var proxy = new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
        return (T) proxy.getProxy();
    }

    DriverManagerDataSource source(String targetSchema) {
        return new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?")
                + "currentSchema=" + targetSchema + ",public", username, password);
    }

    void createLegacyTables(JdbcTemplate target) {
        for (String table : List.of("t_conversation", "t_conversation_summary", "t_message", "t_message_feedback", "t_query_term_mapping")) {
            int start = schemaSql.indexOf("CREATE TABLE " + table + " (");
            int end = schemaSql.indexOf("\n);", start) + 3;
            assertTrue(start >= 0 && end > start, "找不到基础表 " + table);
            String sql = schemaSql.substring(start, end)
                    .replaceAll("(?m)^\\s*sources\\s+JSONB[^\\n]*\\n", "");
            target.execute(sql);
        }
    }

    @Test void termNormalizationUsesPriorityWithoutRecursiveReplacement() {
        jdbc.execute("INSERT INTO t_query_term_mapping(id,source_term,target_term,match_type,priority,enabled,deleted) VALUES " +
                "('one','AI','人工智能',1,1,1,0),('two','人工智能','替换错误',1,2,1,0)," +
                "('three','事务','忽略',1,1,0,0)");
        var terms = new com.documind.rag.service.QueryTermNormalizer(jdbc);
        assertEquals("人工智能与事务", terms.normalize("AI与事务"));
    }

    RagChatRequest request(String key) { return request(key, null); }
    RagChatRequest request(String key, String conversationId) {
        return new RagChatRequest("什么是事务？", List.of("kb"), conversationId, key);
    }
    int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class); }
    String status(String taskId) {
        return jdbc.queryForObject("SELECT status FROM t_chat_task WHERE id=?", String.class, taskId);
    }
    String content(String messageId) {
        return jdbc.queryForObject("SELECT content FROM t_message WHERE id=?", String.class, messageId);
    }
    List<RagCitation> sources() { return List.of(new RagCitation(1, "kb", "doc", "chunk", "事务😀证据", 0.12, "事务指南.pdf", "pdf")); }

    <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> operation : List.of(first, second)) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new TimeoutException("并发起跑超时");
                    return operation.call();
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            return List.of(futures.get(0).get(20, TimeUnit.SECONDS), futures.get(1).get(20, TimeUnit.SECONDS));
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test void migrationPreservesLegacyRowsAndCanRunTwice() {
        String legacySchema = "rag_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + legacySchema);
        try {
            var legacy = new JdbcTemplate(source(legacySchema));
            createLegacyTables(legacy);
            legacy.update("INSERT INTO t_conversation(id,conversation_id,user_id,title) VALUES ('row','old','alice','旧会话')");
            legacy.update("INSERT INTO t_message(id,conversation_id,user_id,role,content) VALUES ('message','old','alice','assistant','旧回答')");
            legacy.execute(migrationSql);
            legacy.execute(migrationSql);
            assertEquals("旧回答", legacy.queryForObject("SELECT content FROM t_message WHERE id='message'", String.class));
            assertEquals("[]", legacy.queryForObject("SELECT sources::text FROM t_message WHERE id='message'", String.class));
            assertEquals(0, legacy.queryForObject("SELECT count(*) FROM t_chat_task", Integer.class));
            assertEquals(1, legacy.queryForObject("SELECT count(*) FROM t_conversation", Integer.class));
        } finally {
            admin.execute("DROP SCHEMA " + legacySchema + " CASCADE");
        }
    }

    @Test void beginAtomicallyCreatesConversationQuestionAnswerAndTask() {
        var task = tasks.begin("alice", request("first"));
        assertTrue(task.created());
        assertEquals("RUNNING", task.status());
        assertEquals(1, count("t_conversation"));
        assertEquals(2, count("t_message"));
        assertEquals(1, count("t_chat_task"));
        assertEquals("什么是事务？", content(task.userMessageId()));
        assertEquals("", content(task.messageId()));
        assertEquals(task.conversationId(), conversations.list("alice", 1, 50).get(0).conversationId());
        assertEquals(List.of("user", "assistant"), conversations.history("alice", task.conversationId(), 1, 50)
                .stream().map(message -> message.role()).toList());
    }

    @Test void requestReplayReturnsExistingIdentityWithoutCreatingRowsOrRecheckingCatalog() {
        var first = tasks.begin("alice", request("same"));
        clearInvocations(catalog);
        var replay = tasks.begin("alice", request("same"));
        assertFalse(replay.created());
        assertEquals(first.taskId(), replay.taskId());
        assertEquals(first.conversationId(), replay.conversationId());
        assertEquals(first.messageId(), replay.messageId());
        assertEquals(1, count("t_conversation"));
        assertEquals(2, count("t_message"));
        verifyNoInteractions(catalog);
        assertTrue(tasks.complete("alice", first.taskId(), "回答", List.of()));
        assertEquals("SUCCESS", tasks.begin("alice", request("same")).status());
        assertEquals(1, count("t_chat_task"));
    }

    @Test void concurrentNewConversationReplayLeavesNoOrphanConversationOrMessages() throws Exception {
        var barrier = new CyclicBarrier(2);
        when(catalog.requireReady("kb")).thenAnswer(call -> {
            barrier.await(10, TimeUnit.SECONDS);
            return new KnowledgeBaseCatalog.Scope("kb", "共享库", "space", "embedding");
        });
        var results = race(() -> tasks.begin("alice", request("parallel")),
                () -> tasks.begin("alice", request("parallel")));
        assertEquals(results.get(0).taskId(), results.get(1).taskId());
        assertEquals(1, results.stream().filter(ChatTaskService.Registration::created).count());
        assertEquals(1, count("t_conversation"));
        assertEquals(2, count("t_message"));
        assertEquals(1, count("t_chat_task"));
    }

    @Test void requestKeyCannotBeReusedWithDifferentQuestionKbOrConversation() {
        var first = tasks.begin("alice", request("key"));
        for (var changed : List.of(
                new RagChatRequest("不同问题", List.of("kb"), null, "key"),
                new RagChatRequest("什么是事务？", List.of("other"), null, "key"),
                request("key", first.conversationId()))) {
            assertThrows(ClientException.class, () -> tasks.begin("alice", changed));
        }
        assertEquals(1, count("t_chat_task"));
        assertEquals(2, count("t_message"));
    }

    @Test void concurrentReplayInExistingConversationDoesNotDuplicateMessages() throws Exception {
        var first = tasks.begin("alice", request("first"));
        assertTrue(tasks.complete("alice", first.taskId(), "第一轮", List.of()));
        var barrier = new CyclicBarrier(2);
        when(catalog.requireReady("kb")).thenAnswer(call -> {
            barrier.await(10, TimeUnit.SECONDS);
            return new KnowledgeBaseCatalog.Scope("kb", "共享库", "space", "embedding");
        });
        var results = race(() -> tasks.begin("alice", request("repeat", first.conversationId())),
                () -> tasks.begin("alice", request("repeat", first.conversationId())));
        assertEquals(results.get(0).taskId(), results.get(1).taskId());
        assertEquals(1, results.stream().filter(ChatTaskService.Registration::created).count());
        assertEquals(1, count("t_conversation"));
        assertEquals(4, count("t_message"));
        assertEquals(2, count("t_chat_task"));
    }

    @Test void concurrentDifferentPayloadsWithSameRequestKeyCannotReplayEachOther() throws Exception {
        var barrier = new CyclicBarrier(2);
        when(catalog.requireReady("kb")).thenAnswer(call -> {
            barrier.await(10, TimeUnit.SECONDS);
            return new KnowledgeBaseCatalog.Scope("kb", "共享库", "space", "embedding");
        });
        Callable<Boolean> first = () -> {
            try { tasks.begin("alice", request("collision")); return true; }
            catch (ClientException expected) { return false; }
        };
        Callable<Boolean> second = () -> {
            try {
                tasks.begin("alice", new RagChatRequest("另一个问题", List.of("kb"), null, "collision"));
                return true;
            } catch (ClientException expected) { return false; }
        };
        assertEquals(1, race(first, second).stream().filter(Boolean::booleanValue).count());
        assertEquals(1, count("t_conversation"));
        assertEquals(2, count("t_message"));
        assertEquals(1, count("t_chat_task"));
    }

    @Test void registrationCommitsIndependentlyOfCallingTransactionAndCatalogRunsWithoutTransaction() {
        var registration = new AtomicReference<ChatTaskService.Registration>();
        assertThrows(IllegalStateException.class, () -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            registration.set(tasks.begin("alice", request("outer")));
            throw new IllegalStateException("回滚外层事务");
        }));
        assertNotNull(registration.get());
        assertEquals("RUNNING", status(registration.get().taskId()));
        assertEquals(1, count("t_conversation"));
        assertEquals(2, count("t_message"));
        assertEquals(1, count("t_chat_task"));
    }

    @Test void differentUsersCanUseSameRequestKey() {
        var alice = tasks.begin("alice", request("key"));
        var bob = tasks.begin("bob", request("key"));
        assertNotEquals(alice.taskId(), bob.taskId());
        assertEquals(2, count("t_conversation"));
        assertEquals(4, count("t_message"));
        assertEquals(1, conversations.list("alice", 1, 50).size());
        assertEquals(bob.conversationId(), conversations.list("bob", 1, 50).get(0).conversationId());
    }

    @Test void existingConversationRejectsSecondActiveTaskAndAllowsNextAfterFinish() {
        var first = tasks.begin("alice", request("first"));
        assertThrows(ClientException.class, () -> tasks.begin("alice", request("second", first.conversationId())));
        assertEquals(2, count("t_message"));
        assertEquals(1, count("t_chat_task"));
        assertTrue(tasks.complete("alice", first.taskId(), "第一轮", List.of()));
        var next = tasks.begin("alice", request("second", first.conversationId()));
        assertEquals(first.conversationId(), next.conversationId());
        assertEquals(1, count("t_conversation"));
        assertEquals(4, count("t_message"));
        assertEquals(2, count("t_chat_task"));
    }

    @Test void concurrentContinuationCreatesOnlyOneRunningTask() throws Exception {
        var first = tasks.begin("alice", request("first"));
        assertTrue(tasks.complete("alice", first.taskId(), "第一轮", List.of()));
        Callable<Boolean> a = () -> {
            try { tasks.begin("alice", request("a", first.conversationId())); return true; }
            catch (ClientException expected) { return false; }
        };
        Callable<Boolean> b = () -> {
            try { tasks.begin("alice", request("b", first.conversationId())); return true; }
            catch (ClientException expected) { return false; }
        };
        assertEquals(1, race(a, b).stream().filter(Boolean::booleanValue).count());
        assertEquals(2, count("t_chat_task"));
        assertEquals(4, count("t_message"));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM t_chat_task WHERE status='RUNNING'", Integer.class));
    }

    @Test void historicalCitationWithoutDocumentMetadataRemainsReadable() {
        var task = tasks.begin("alice", request("legacy-source"));
        assertTrue(tasks.complete("alice", task.taskId(), "历史回答", List.of()));
        jdbc.update("UPDATE t_message SET sources=?::jsonb WHERE id=?",
                "[{\"index\":1,\"kbId\":\"kb\",\"docId\":\"doc\",\"chunkId\":\"chunk\",\"snippet\":\"旧证据\",\"distance\":0.12}]", task.messageId());
        var citation = conversations.history("alice", task.conversationId(), 1, 50).get(1).sources().get(0);
        assertEquals("旧证据", citation.snippet());
        assertNull(citation.docName());
        assertNull(citation.fileType());
    }

    @Test void completionPersistsCitationJsonAndHistoryMetadataInStableOrder() throws Exception {
        var task = tasks.begin("alice", request("first"));
        assertTrue(tasks.complete("alice", task.taskId(), "事务保证原子性", sources()));
        var history = conversations.history("alice", task.conversationId(), 1, 50);
        assertEquals(task.userMessageId(), history.get(0).id());
        assertEquals(task.messageId(), history.get(1).id());
        assertEquals("事务保证原子性", history.get(1).content());
        assertEquals("SUCCESS", history.get(1).status());
        assertEquals(task.taskId(), history.get(1).taskId());
        assertEquals(sources(), history.get(1).sources());
        assertNotNull(jdbc.queryForObject("SELECT finished_at FROM t_chat_task WHERE id=?", Date.class, task.taskId()));
        assertEquals("事务😀证据", json.readTree(jdbc.queryForObject(
                "SELECT sources::text FROM t_message WHERE id=?", String.class, task.messageId())).get(0).get("snippet").asText());
    }

    @Test void paginationReturnsLatestPageInChronologicalOrderAndConversationListIsBounded() {
        var first = tasks.begin("alice", request("one"));
        assertTrue(tasks.complete("alice", first.taskId(), "第一轮", List.of()));
        var second = tasks.begin("alice", request("two", first.conversationId()));
        assertTrue(tasks.complete("alice", second.taskId(), "第二轮", List.of()));
        assertEquals(List.of(second.userMessageId(), second.messageId()),
                conversations.history("alice", first.conversationId(), 1, 2).stream().map(message -> message.id()).toList());
        assertEquals(List.of(first.userMessageId(), first.messageId()),
                conversations.history("alice", first.conversationId(), 2, 2).stream().map(message -> message.id()).toList());
        var other = tasks.begin("alice", request("other"));
        jdbc.update("UPDATE t_conversation SET last_time='2000-01-01' WHERE conversation_id=?", first.conversationId());
        assertEquals(other.conversationId(), conversations.list("alice", 1, 1).get(0).conversationId());
        assertEquals(first.conversationId(), conversations.list("alice", 2, 1).get(0).conversationId());
        assertTrue(conversations.list("alice", 3, 1).isEmpty());
    }

    @Test void foreignUserCannotReadMutateContinueOrFinishOthersResources() {
        var task = tasks.begin("alice", request("first"));
        assertTrue(conversations.list("bob", 1, 50).isEmpty());
        assertThrows(ClientException.class, () -> conversations.history("bob", task.conversationId(), 1, 50));
        assertThrows(ClientException.class, () -> conversations.rename("bob", task.conversationId(), "入侵"));
        assertThrows(ClientException.class, () -> conversations.delete("bob", task.conversationId()));
        assertThrows(ClientException.class, () -> tasks.begin("bob", request("foreign", task.conversationId())));
        assertThrows(ClientException.class, () -> tasks.complete("bob", task.taskId(), "入侵", List.of()));
        assertThrows(ClientException.class, () -> tasks.cancel("bob", task.taskId(), "入侵", List.of()));
        assertThrows(ClientException.class, () -> tasks.fail("bob", task.taskId(), "入侵", List.of(), ChatTaskService.Failure.GENERATION_FAILED));
        assertEquals("RUNNING", status(task.taskId()));
        assertEquals("", content(task.messageId()));
        assertEquals(2, count("t_message"));
    }

    @Test void renameNormalizesTitleAndRejectsBlankWithoutChangingConversation() {
        var task = tasks.begin("alice", request("first"));
        conversations.rename("alice", task.conversationId(), "  数据库事务  ");
        assertEquals("数据库事务", conversations.list("alice", 1, 50).get(0).title());
        assertThrows(ClientException.class, () -> conversations.rename("alice", task.conversationId(), " \n\t "));
        assertThrows(ClientException.class, () -> conversations.rename("alice", task.conversationId(), "字".repeat(129)));
        assertEquals("数据库事务", conversations.list("alice", 1, 50).get(0).title());
    }

    @Test void cancellationPreservesPartialAnswerAndCannotBeOverwrittenByLateCallbacks() {
        var task = tasks.begin("alice", request("first"));
        assertTrue(tasks.cancel("alice", task.taskId(), "部分回答", sources()));
        assertFalse(tasks.complete("alice", task.taskId(), "迟到成功", List.of()));
        assertFalse(tasks.fail("alice", task.taskId(), "迟到失败", List.of(), ChatTaskService.Failure.GENERATION_FAILED));
        assertFalse(tasks.cancel("alice", task.taskId(), "重复取消", List.of()));
        assertEquals("CANCELLED", status(task.taskId()));
        assertEquals("部分回答", content(task.messageId()));
        assertEquals(sources(), conversations.history("alice", task.conversationId(), 1, 50).get(1).sources());
    }

    @Test void failurePreservesPartialAnswerAndSafeReasonWithoutLateSuccess() {
        var task = tasks.begin("alice", request("first"));
        assertTrue(tasks.fail("alice", task.taskId(), "中断前回答", sources(), ChatTaskService.Failure.GENERATION_FAILED));
        assertFalse(tasks.complete("alice", task.taskId(), "迟到成功", List.of()));
        assertFalse(tasks.cancel("alice", task.taskId(), "迟到取消", List.of()));
        var answer = conversations.history("alice", task.conversationId(), 1, 50).get(1);
        assertEquals("FAILED", answer.status());
        assertEquals("GENERATION_FAILED", answer.errorCode());
        assertEquals("模型生成失败", answer.errorMessage());
        assertEquals("中断前回答", answer.content());
    }

    @Test void concurrentCancelAndCompleteChooseOneTerminalStateWithMatchingAnswer() throws Exception {
        var task = tasks.begin("alice", request("first"));
        var results = race(() -> tasks.cancel("alice", task.taskId(), "取消片段", sources()),
                () -> tasks.complete("alice", task.taskId(), "完整答案", List.of()));
        assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
        if (results.get(0)) {
            assertEquals("CANCELLED", status(task.taskId()));
            assertEquals("取消片段", content(task.messageId()));
        } else {
            assertEquals("SUCCESS", status(task.taskId()));
            assertEquals("完整答案", content(task.messageId()));
        }
    }

    @Test void deletionCancelsTaskHidesMessagesAndRejectsLateCompletionOrReplay() {
        var task = tasks.begin("alice", request("first"));
        conversations.delete("alice", task.conversationId());
        assertEquals("CANCELLED", status(task.taskId()));
        assertEquals("CONVERSATION_DELETED", jdbc.queryForObject("SELECT error_code FROM t_chat_task WHERE id=?", String.class, task.taskId()));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM t_message WHERE deleted=1", Integer.class));
        assertTrue(conversations.list("alice", 1, 50).isEmpty());
        assertThrows(ClientException.class, () -> conversations.history("alice", task.conversationId(), 1, 50));
        assertThrows(ClientException.class, () -> tasks.begin("alice", request("first")));
        assertThrows(ClientException.class, () -> tasks.begin("alice", request("new", task.conversationId())));
        assertFalse(tasks.complete("alice", task.taskId(), "迟到回答", sources()));
        assertEquals("", content(task.messageId()));
    }

    @Test void deletionRacingCompletionCannotRestoreDeletedConversation() throws Exception {
        var task = tasks.begin("alice", request("first"));
        race(() -> { conversations.delete("alice", task.conversationId()); return true; },
                () -> tasks.complete("alice", task.taskId(), "完整答案", sources()));
        assertEquals(1, jdbc.queryForObject("SELECT deleted FROM t_conversation WHERE conversation_id=?", Integer.class, task.conversationId()));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM t_message WHERE deleted=1", Integer.class));
        assertTrue(conversations.list("alice", 1, 50).isEmpty());
        assertNotEquals("RUNNING", status(task.taskId()));
        assertFalse(tasks.complete("alice", task.taskId(), "复活", List.of()));
    }

    @Test void expiredTaskIsRecoveredOnceWithoutRegeneration() {
        var task = tasks.begin("alice", request("first"));
        jdbc.update("UPDATE t_chat_task SET deadline_at=CURRENT_TIMESTAMP-interval '1 second' WHERE id=?", task.taskId());
        clearInvocations(catalog);
        assertEquals(1, tasks.recoverExpired());
        assertEquals(0, tasks.recoverExpired());
        assertEquals("FAILED", status(task.taskId()));
        assertEquals("TIMEOUT", jdbc.queryForObject("SELECT error_code FROM t_chat_task WHERE id=?", String.class, task.taskId()));
        assertFalse(tasks.complete("alice", task.taskId(), "迟到回答", sources()));
        assertEquals("", content(task.messageId()));
        assertEquals(1, count("t_chat_task"));
        verifyNoInteractions(catalog);
    }

    @Test void expiredTaskCannotPublishSuccessEvenBeforeRecoveryJobRuns() {
        var task = tasks.begin("alice", request("first"));
        jdbc.update("UPDATE t_chat_task SET deadline_at=CURRENT_TIMESTAMP-interval '1 second' WHERE id=?", task.taskId());
        assertFalse(tasks.complete("alice", task.taskId(), "过期回答", sources()));
        assertEquals("FAILED", status(task.taskId()));
        assertEquals("", content(task.messageId()));
    }

    @Test void databaseDeadlineGateRejectsSuccessAfterJavaPrecheckWithoutSleeping() {
        var task = tasks.begin("alice", request("deadline-race"));
        var gatedMapper = mock(ChatTaskMapper.class, AdditionalAnswers.delegatesTo(taskMapper));
        doAnswer(call -> {
            var finishing = (com.documind.rag.dao.entity.ChatTaskDO) call.getArgument(0);
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            if ("SUCCESS".equals(finishing.getStatus()))
                jdbc.update("UPDATE t_chat_task SET deadline_at=clock_timestamp() WHERE id=?", finishing.getId());
            return taskMapper.finish(finishing);
        }).when(gatedMapper).finish(any(com.documind.rag.dao.entity.ChatTaskDO.class));
        var gated = proxy(new ChatTaskService(conversationMapper, messageMapper, gatedMapper, catalog,
                new RagChatProperties(), json, validators.getValidator(), transactions));
        assertFalse(gated.complete("alice", task.taskId(), "越过截止时间的回答", sources()));
        assertEquals("RUNNING", status(task.taskId()));
        assertEquals("", content(task.messageId()));
        assertEquals("[]", jdbc.queryForObject("SELECT sources::text FROM t_message WHERE id=?", String.class, task.messageId()));
        assertEquals(1, tasks.recoverExpired());
        assertEquals("FAILED", status(task.taskId()));
        assertEquals("TIMEOUT", jdbc.queryForObject("SELECT error_code FROM t_chat_task WHERE id=?", String.class, task.taskId()));
    }

    @Test void beginRollsBackConversationAndBothMessagesWhenTaskInsertFails() {
        jdbc.execute("ALTER TABLE t_chat_task ADD CONSTRAINT reject_task CHECK (request_id<>'reject')");
        try {
            assertThrows(DataAccessException.class, () -> tasks.begin("alice", request("reject")));
            assertEquals(0, count("t_conversation"));
            assertEquals(0, count("t_message"));
            assertEquals(0, count("t_chat_task"));
        } finally {
            jdbc.execute("ALTER TABLE t_chat_task DROP CONSTRAINT reject_task");
        }
    }

    @Test void completionRollsBackTerminalStateAndSourcesWhenAnswerWriteFails() {
        var task = tasks.begin("alice", request("first"));
        jdbc.execute("ALTER TABLE t_message ADD CONSTRAINT reject_answer CHECK (content<>'拒绝写入')");
        assertThrows(DataAccessException.class, () -> tasks.complete("alice", task.taskId(), "拒绝写入", sources()));
        assertEquals("RUNNING", status(task.taskId()));
        assertNull(jdbc.queryForObject("SELECT finished_at FROM t_chat_task WHERE id=?", Date.class, task.taskId()));
        assertEquals("", content(task.messageId()));
        assertEquals("[]", jdbc.queryForObject("SELECT sources::text FROM t_message WHERE id=?", String.class, task.messageId()));
        jdbc.execute("ALTER TABLE t_message DROP CONSTRAINT reject_answer");
        assertTrue(tasks.complete("alice", task.taskId(), "正常回答", sources()));
    }
}
