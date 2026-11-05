package com.documind.rag;

import com.documind.foundation.context.LoginUser;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.controller.ConversationController;
import com.documind.rag.controller.RagChatController;
import com.documind.rag.controller.dto.RagChatRequest;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.RagRetrievalResult;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.service.ChatTaskService;
import com.documind.rag.service.RagChatService;
import com.documind.rag.stream.RagEvents;
import com.documind.repository.chat.ChatClient;
import com.documind.repository.chat.ChatRequest;
import com.documind.repository.embedding.config.AiModelProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.MediaType;
import org.springframework.http.HttpOutputMessage;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "DOCUMIND_TEST_JDBC_URL", matches = ".+")
class RagChatFlowIntegrationTest {
    private final RagPersistenceIntegrationTest db = new RagPersistenceIntegrationTest();
    private final List<Runtime> runtimes = new ArrayList<>();
    private final RagRetrievalService retrieval = mock(RagRetrievalService.class);

    @BeforeAll void setup() throws Exception { db.setup(); }

    @BeforeEach void reset() {
        db.resetDatabase();
        org.mockito.Mockito.reset(retrieval);
        when(retrieval.retrieve(anyString(), anyString())).thenReturn(evidence());
        UserContext.set(LoginUser.builder().userId("alice").role("user").build());
    }

    @AfterEach void closeRuntimes() throws Exception {
        Throwable failure = null;
        try {
            for (var runtime : runtimes) {
                try { runtime.close(); }
                catch (Exception | AssertionError e) {
                    if (failure == null) failure = e;
                    else failure.addSuppressed(e);
                }
            }
        } finally {
            runtimes.clear();
            UserContext.clear();
        }
        if (failure instanceof Exception e) throw e;
        if (failure instanceof AssertionError e) throw e;
    }

    @AfterAll void cleanup() { db.cleanup(); }

    private RagRetrievalResult evidence() {
        return new RagRetrievalResult(new KnowledgeBaseCatalog.Scope("kb", "共享库", "space", "embedding"),
                List.of(new Hit("chunk", "doc", "kb", "事务保证原子性😀", 0.12, "事务指南.pdf", "pdf")));
    }

    private Runtime runtime(ControlledClient client) { return runtime(client, new RagChatProperties(), false, false); }

    private Runtime runtime(ControlledClient client, RagChatProperties properties, boolean shortDeadline, boolean reject) {
        return runtime(client, properties, shortDeadline, reject, false);
    }

    private Runtime runtime(ControlledClient client, RagChatProperties properties, boolean shortDeadline, boolean reject, boolean enableRewrite) {
        properties.setQueryRewriteEnabled(enableRewrite);
        var executor = Executors.newFixedThreadPool(2);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var tasks = shortDeadline ? db.proxy(new ChatTaskService(db.conversationMapper, db.messageMapper, db.taskMapper,
                db.catalog, properties, db.json, db.validators.getValidator(), db.transactions)) : db.tasks;
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("configured-model");
        Executor admission = reject ? command -> { throw new RejectedExecutionException("test"); } : executor;
        var chat = new RagChatService(tasks, retrieval, new RagPromptBuilder(properties, db.json),
                new com.documind.rag.history.RagHistoryStore(db.jdbc, db.transactions), new com.documind.rag.service.QueryTermNormalizer(db.jdbc),
                new com.documind.rag.service.QueryRewriteService(properties, db.json), db.json, client,
                models, properties, admission, scheduler);
        var runtime = new Runtime(chat, client, executor, scheduler);
        runtimes.add(runtime);
        return runtime;
    }

    private final class Runtime implements AutoCloseable {
        final RagChatService chat;
        final ControlledClient client;
        final ExecutorService executor;
        final ScheduledExecutorService scheduler;
        final AtomicBoolean finishObservedAfterCommit = new AtomicBoolean();
        final MockMvc mvc;

        Runtime(RagChatService chat, ControlledClient client, ExecutorService executor, ScheduledExecutorService scheduler) {
            this.chat = chat;
            this.client = client;
            this.executor = executor;
            this.scheduler = scheduler;
            var converter = new MappingJackson2HttpMessageConverter(db.json) {
                @Override protected void writeInternal(Object object, Type type, HttpOutputMessage output) throws IOException {
                    if (object instanceof RagEvents.Finish finish && "SUCCESS".equals(finish.status())) {
                        finishObservedAfterCommit.set("SUCCESS".equals(db.status(finish.taskId()))
                                && !db.content(finish.messageId()).isEmpty());
                    }
                    super.writeInternal(object, type, output);
                }
            };
            mvc = MockMvcBuilders.standaloneSetup(new RagChatController(db.catalog, chat),
                    new ConversationController(db.conversations, chat))
                    .setMessageConverters(new StringHttpMessageConverter(StandardCharsets.UTF_8), converter).build();
        }

        MvcResult postChat(RagChatRequest request) throws Exception {
            return mvc.perform(post("/rag/v3/chat").contentType(MediaType.APPLICATION_JSON)
                            .content(db.json.writeValueAsBytes(request)))
                    .andExpect(request().asyncStarted()).andExpect(header().string("X-Accel-Buffering", "no")).andReturn();
        }

        List<Event> events(MvcResult result) throws Exception {
            result.getAsyncResult(10_000);
            String body = mvc.perform(asyncDispatch(result)).andExpect(status().isOk()).andReturn()
                    .getResponse().getContentAsString(StandardCharsets.UTF_8);
            var events = new ArrayList<Event>();
            for (String block : body.replace("\r\n", "\n").split("\n\n")) {
                String name = null;
                var data = new StringBuilder();
                for (String line : block.split("\n")) {
                    if (line.startsWith("event:")) name = line.substring(6).strip();
                    if (line.startsWith("data:")) data.append(line.substring(5).strip());
                }
                if (name != null) events.add(new Event(name, db.json.readTree(data.toString())));
            }
            return events;
        }

        @Override public void close() throws Exception {
            try {
                chat.close();
            } finally {
                client.release.countDown();
                executor.shutdownNow();
                scheduler.shutdownNow();
                assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "模型线程未退出");
                assertTrue(scheduler.awaitTermination(10, TimeUnit.SECONDS), "截止时间线程未退出");
            }
        }
    }

    private record Event(String name, JsonNode data) { }

    private static List<String> names(List<Event> events) { return events.stream().map(Event::name).toList(); }
    private static JsonNode data(List<Event> events, String name) {
        return events.stream().filter(e -> e.name().equals(name)).findFirst().orElseThrow().data();
    }

    /** The fake can ignore cancellation until released to exercise genuinely late callbacks. */
    private static final class ControlledClient implements ChatClient, ChatClient.Call {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch cancelled = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch exited = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        final AtomicBoolean inTransaction = new AtomicBoolean();
        final AtomicReference<ChatRequest> request = new AtomicReference<>();
        final List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        boolean intermediateResponses;
        boolean blockRewrite;
        boolean failSummary;
        String[] deltas = {"事务", "保证原子性"};
        boolean block;
        boolean ignoreCancel;
        boolean lateDelta;
        boolean fail;

        @Override public Call newCall(ChatRequest request) {
            calls.incrementAndGet();
            this.request.set(request);
            this.requests.add(request);
            return this;
        }

        @Override public void execute(DeltaListener listener) {
            inTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            try {
                if (intermediateResponses && request.get().messages().get(0).content().contains("将问题改写")) {
                    if (blockRewrite) { entered.countDown(); release.await(10, TimeUnit.SECONDS); }
                    listener.onDelta("{\"rewrite\":\"独立问题\",\"sub_questions\":[]}");
                    return;
                }
                if (intermediateResponses && request.get().messages().get(0).content().contains("压缩成简短事实摘要")) {
                    if (failSummary) throw new IllegalStateException("controlled summary failure");
                    listener.onDelta("摘要：用户讨论事务");
                    return;
                }
                for (String delta : deltas) listener.onDelta(delta);
                entered.countDown();
                if (block && !release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("模型等待超时");
                if (lateDelta) listener.onDelta("迟到结果");
                if (fail) throw new IllegalStateException("模拟模型故障，不应泄漏");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("模型线程中断");
            } finally {
                entered.countDown();
                exited.countDown();
            }
        }

        @Override public void cancel() {
            cancelled.countDown();
            if (!ignoreCancel) release.countDown();
        }
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(10, TimeUnit.SECONDS), "等待模型状态超时");
    }

    private String taskId() { return db.jdbc.queryForObject("SELECT id FROM t_chat_task", String.class); }
    private ChatTaskService.State state() { return db.tasks.state("alice", taskId()); }
    private String errorCode(String task) {
        return db.jdbc.queryForObject("SELECT error_code FROM t_chat_task WHERE id=?", String.class, task);
    }

    @Test void multiTurnRewriteAndSummaryReachTheAnswerPrompt() throws Exception {
        var client = new ControlledClient();
        client.intermediateResponses = true;
        var properties = new RagChatProperties();
        properties.setHistoryKeepTurns(1);
        properties.setSummaryStartTurns(2);
        var runtime = runtime(client, properties, false, false, true);
        var first = runtime.events(runtime.postChat(new RagChatRequest("事务是什么？", List.of("kb"), null, "history-1")));
        String conversation = data(first, "meta").get("conversationId").asText();
        var second = runtime.events(runtime.postChat(new RagChatRequest("它有什么作用？", List.of("kb"), conversation, "history-2")));
        assertEquals("SUCCESS", data(second, "finish").get("status").asText());
        var third = runtime.events(runtime.postChat(new RagChatRequest("再解释一次", List.of("kb"), conversation, "history-3")));
        assertEquals("SUCCESS", data(third, "finish").get("status").asText());
        String prompt = client.request.get().messages().get(1).content();
        assertTrue(prompt.contains("摘要：用户讨论事务"));
        assertTrue(prompt.contains("它有什么作用？"));
        assertTrue(prompt.contains("再解释一次"));
        assertEquals(1, db.jdbc.queryForObject("SELECT count(*) FROM t_conversation_summary WHERE user_id='alice' AND deleted=0", Integer.class));
        verify(retrieval, atLeastOnce()).retrieve("kb", "独立问题");
    }

    @Test void historyCharacterOverflowTriggersSummaryBeforeTurnThreshold() throws Exception {
        var client = new ControlledClient();
        client.intermediateResponses = true;
        var properties = new RagChatProperties();
        properties.setMaxHistoryChars(1);
        properties.setSummaryStartTurns(9);
        var runtime = runtime(client, properties, false, false, true);
        var first = runtime.events(runtime.postChat(new RagChatRequest("事务是什么？", List.of("kb"), null, "budget-1")));
        String conversation = data(first, "meta").get("conversationId").asText();
        var second = runtime.events(runtime.postChat(new RagChatRequest("它呢？", List.of("kb"), conversation, "budget-2")));
        assertEquals("SUCCESS", data(second, "finish").get("status").asText());
        assertTrue(client.request.get().messages().get(1).content().contains("摘要：用户讨论事务"));
    }

    @Test void failedSummaryFallsBackToRecentHistory() throws Exception {
        var client = new ControlledClient();
        client.intermediateResponses = true;
        client.failSummary = true;
        var properties = new RagChatProperties();
        properties.setHistoryKeepTurns(1);
        properties.setSummaryStartTurns(2);
        var runtime = runtime(client, properties, false, false, true);
        var first = runtime.events(runtime.postChat(new RagChatRequest("第一个问题", List.of("kb"), null, "summary-fail-1")));
        String conversation = data(first, "meta").get("conversationId").asText();
        runtime.events(runtime.postChat(new RagChatRequest("最近问题", List.of("kb"), conversation, "summary-fail-2")));
        var third = runtime.events(runtime.postChat(new RagChatRequest("当前问题", List.of("kb"), conversation, "summary-fail-3")));
        assertEquals("SUCCESS", data(third, "finish").get("status").asText());
        assertTrue(client.request.get().messages().get(1).content().contains("最近问题"));
        assertEquals(0, db.jdbc.queryForObject("SELECT count(*) FROM t_conversation_summary", Integer.class));
    }

    @Test void stoppingDuringRewriteDoesNotStartRetrieval() throws Exception {
        var client = new ControlledClient();
        client.intermediateResponses = true;
        client.blockRewrite = true;
        var runtime = runtime(client, new RagChatProperties(), false, false, true);
        var result = runtime.postChat(db.request("stop-rewrite"));
        await(client.entered);
        runtime.chat.stop("alice", taskId());
        runtime.events(result);
        assertEquals("CANCELLED", state().status());
        verifyNoInteractions(retrieval);
    }

    @Test void goldenPathPersistsBeforeFinishAndPassesRequestAndConfiguredModel() throws Exception {
        var client = new ControlledClient();
        var runtime = runtime(client);
        var result = runtime.postChat(new RagChatRequest("解释事务？", List.of("kb"), null, "golden"));
        var events = runtime.events(result);
        assertEquals(List.of("meta", "message", "message", "sources", "finish"), names(events));
        var meta = data(events, "meta");
        var state = db.tasks.state("alice", meta.get("taskId").asText());
        assertEquals(state.conversationId(), meta.get("conversationId").asText());
        assertEquals(state.messageId(), meta.get("messageId").asText());
        assertEquals("response", data(events, "message").get("type").asText());
        assertEquals("事务", data(events, "message").get("delta").asText());
        assertEquals("SUCCESS", data(events, "finish").get("status").asText());
        assertEquals("SUCCESS", db.status(state.taskId()));
        assertEquals("事务保证原子性", db.content(state.messageId()));
        var source = data(events, "sources").get("sources").get(0);
        assertEquals("chunk", source.get("chunkId").asText());
        assertEquals("doc", source.get("docId").asText());
        assertEquals("kb", source.get("kbId").asText());
        assertEquals("事务指南.pdf", source.get("docName").asText());
        assertEquals("pdf", source.get("fileType").asText());
        assertEquals(source, db.json.readTree(db.jdbc.queryForObject(
                "SELECT sources::text FROM t_message WHERE id=?", String.class, state.messageId())).get(0));
        assertTrue(runtime.finishObservedAfterCommit.get(), "finish 必须在提交答案后序列化");
        verify(retrieval).retrieve("kb", "解释事务？");
        assertEquals("configured-model", client.request.get().modelId());
        assertTrue(client.request.get().messages().get(1).content().contains("解释事务？"));
        assertTrue(client.request.get().messages().get(1).content().contains("事务保证原子性😀"));
        assertFalse(client.inTransaction.get(), "模型调用不能持有事务");
    }

    @Test void noEvidenceSkipsModelAndPersistsExplanation() throws Exception {
        when(retrieval.retrieve(anyString(), anyString())).thenReturn(new RagRetrievalResult(evidence().scope(), List.of()));
        var client = new ControlledClient();
        var runtime = runtime(client);
        var events = runtime.events(runtime.postChat(db.request("empty")));
        assertEquals(List.of("meta", "message", "sources", "finish"), names(events));
        assertTrue(db.content(state().messageId()).contains("暂无足够依据"));
        assertEquals("SUCCESS", state().status());
        assertTrue(data(events, "sources").get("sources").isEmpty());
        assertEquals(0, client.calls.get());
    }

    @Test void modelFailurePersistsPartialAnswerAndEmitsOnlyError() throws Exception {
        var client = new ControlledClient();
        client.deltas = new String[]{"部分回答"};
        client.fail = true;
        var runtime = runtime(client);
        var events = runtime.events(runtime.postChat(db.request("failure")));
        assertEquals(List.of("meta", "message", "error"), names(events));
        assertFalse(data(events, "error").get("error").asText().contains("模拟模型故障"));
        assertEquals("FAILED", state().status());
        assertEquals("GENERATION_FAILED", errorCode(taskId()));
        assertEquals("部分回答", db.content(state().messageId()));
        assertFalse(client.inTransaction.get());
    }

    @Test void stopIsOwnedIdempotentAndCancelsBlockingCall() throws Exception {
        var client = new ControlledClient();
        client.deltas = new String[]{"部分回答"};
        client.block = true;
        var runtime = runtime(client);
        var response = runtime.postChat(db.request("stop"));
        await(client.entered);
        var state = state();
        assertThrows(ClientException.class, () -> runtime.chat.stop("bob", state.taskId()));
        assertEquals("RUNNING", db.status(state.taskId()));
        runtime.mvc.perform(post("/rag/v3/stop").param("taskId", state.taskId())).andExpect(status().isOk());
        runtime.chat.stop("alice", state.taskId());
        await(client.cancelled);
        await(client.exited);
        var events = runtime.events(response);
        assertEquals(List.of("meta", "message", "sources", "cancel"), names(events));
        assertEquals("CANCELLED", data(events, "cancel").get("status").asText());
        assertEquals("CANCELLED", db.status(state.taskId()));
        assertEquals("部分回答", db.content(state.messageId()));
    }

    @Test void duplicateRequestReturnsConflictWithOriginalRegistrationWithoutSecondCall() throws Exception {
        var client = new ControlledClient();
        client.block = true;
        var runtime = runtime(client);
        var request = db.request("duplicate");
        var response = runtime.postChat(request);
        await(client.entered);
        var state = state();
        runtime.mvc.perform(post("/rag/v3/chat").contentType(MediaType.APPLICATION_JSON)
                        .content(db.json.writeValueAsBytes(request)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RAG_REQUEST_EXISTS"))
                .andExpect(jsonPath("$.data.taskId").value(state.taskId()))
                .andExpect(jsonPath("$.data.conversationId").value(state.conversationId()))
                .andExpect(jsonPath("$.data.messageId").value(state.messageId()))
                .andExpect(jsonPath("$.data.created").value(false));
        assertEquals(1, client.calls.get());
        assertEquals(1, db.count("t_chat_task"));
        assertEquals(2, db.count("t_message"));
        client.release.countDown();
        assertEquals("finish", names(runtime.events(response)).get(4));
    }

    @Test void deletingConversationCancelsCallAndLateResultCannotRestoreIt() throws Exception {
        var client = new ControlledClient();
        client.deltas = new String[]{"部分"};
        client.block = true;
        client.ignoreCancel = true;
        client.lateDelta = true;
        var runtime = runtime(client);
        var response = runtime.postChat(db.request("delete"));
        await(client.entered);
        var state = state();
        runtime.mvc.perform(delete("/conversations/{id}", state.conversationId())).andExpect(status().isOk());
        await(client.cancelled);
        client.release.countDown();
        await(client.exited);
        var events = runtime.events(response);
        assertFalse(names(events).contains("finish"));
        assertEquals("CANCELLED", db.status(state.taskId()));
        assertEquals("CONVERSATION_DELETED", errorCode(state.taskId()));
        assertEquals(1, db.jdbc.queryForObject("SELECT deleted FROM t_conversation WHERE conversation_id=?", Integer.class, state.conversationId()));
        assertEquals(2, db.jdbc.queryForObject("SELECT count(*) FROM t_message WHERE deleted=1", Integer.class));
        assertEquals("", db.content(state.messageId()));
    }

    @Test void deadlineCancelsCallEvenWithoutAnyTokens() throws Exception {
        var properties = new RagChatProperties();
        properties.setTaskTimeoutSeconds(2);
        var client = new ControlledClient();
        client.deltas = new String[0];
        client.block = true;
        var runtime = runtime(client, properties, true, false);
        var response = runtime.postChat(db.request("timeout"));
        await(client.entered);
        await(client.cancelled);
        var events = runtime.events(response);
        await(client.exited);
        assertEquals(List.of("meta", "error"), names(events));
        assertEquals("FAILED", state().status());
        assertEquals("TIMEOUT", errorCode(taskId()));
        assertEquals("", db.content(state().messageId()));
    }

    @Test void capacityRejectsBeforeInsertAndExecutorRejectionFailsRegisteredTask() throws Exception {
        var properties = new RagChatProperties();
        properties.setMaxConcurrentTasks(1);
        properties.setMaxQueuedTasks(0);
        var client = new ControlledClient();
        client.block = true;
        var runtime = runtime(client, properties, false, false);
        var response = runtime.postChat(db.request("capacity"));
        await(client.entered);
        assertThrows(ClientException.class, () -> runtime.chat.start("alice", db.request("over-capacity")));
        assertEquals(1, db.count("t_chat_task"));
        assertEquals(2, db.count("t_message"));
        assertEquals(1, client.calls.get());
        runtime.chat.stop("alice", taskId());
        runtime.events(response);

        var rejectedClient = new ControlledClient();
        var rejected = runtime(rejectedClient, new RagChatProperties(), false, true);
        var events = rejected.events(rejected.postChat(db.request("rejected")));
        String rejectedId = data(events, "meta").get("taskId").asText();
        assertEquals(List.of("meta", "error"), names(events));
        assertEquals("FAILED", db.status(rejectedId));
        assertEquals("GENERATION_FAILED", errorCode(rejectedId));
        assertEquals(0, rejectedClient.calls.get());
    }

    @Test void duplicateStillReturnsRegistrationWhenCapacityIsFull() throws Exception {
        var properties = new RagChatProperties();
        properties.setMaxConcurrentTasks(1);
        properties.setMaxQueuedTasks(0);
        var client = new ControlledClient();
        client.block = true;
        var runtime = runtime(client, properties, false, false);
        var request = db.request("full-replay");
        var response = runtime.postChat(request);
        await(client.entered);
        String id = taskId();
        runtime.mvc.perform(post("/rag/v3/chat").contentType(MediaType.APPLICATION_JSON)
                        .content(db.json.writeValueAsBytes(request)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RAG_REQUEST_EXISTS"))
                .andExpect(jsonPath("$.data.taskId").value(id));
        assertEquals(1, client.calls.get());
        assertEquals(1, db.count("t_chat_task"));
        runtime.chat.stop("alice", id);
        runtime.events(response);
    }

    @Test void answerWriteFailureRollsBackAndOnlyRecordsFailure() throws Exception {
        db.jdbc.execute("ALTER TABLE t_message ADD CONSTRAINT reject_answer CHECK (content<>'拒绝写入')");
        var client = new ControlledClient();
        client.deltas = new String[]{"拒绝写入"};
        var runtime = runtime(client);
        var events = runtime.events(runtime.postChat(db.request("write-failure")));
        assertEquals(List.of("meta", "message", "error"), names(events));
        assertEquals("FAILED", state().status());
        assertEquals("GENERATION_FAILED", errorCode(taskId()));
        assertEquals("", db.content(state().messageId()));
        assertEquals("[]", db.jdbc.queryForObject("SELECT sources::text FROM t_message WHERE id=?", String.class, state().messageId()));
        assertFalse(runtime.finishObservedAfterCommit.get());
    }

    @Test void outputLimitCountsCodePointsAndRetainsOnlyAcceptedDeltas() throws Exception {
        var properties = new RagChatProperties();
        properties.setMaxAnswerChars(2);
        var client = new ControlledClient();
        client.deltas = new String[]{"😀字", "多"};
        var runtime = runtime(client, properties, false, false);
        var events = runtime.events(runtime.postChat(db.request("limit")));
        assertEquals(List.of("meta", "message", "error"), names(events));
        assertEquals("😀字", data(events, "message").get("delta").asText());
        assertEquals("😀字", db.content(state().messageId()));
        assertEquals("FAILED", state().status());
    }

    @Test void cancelledQueuedWorkIsRemovedWithoutOverAdmittingRunningRetrieval() throws Exception {
        var properties = new RagChatProperties();
        properties.setQueryRewriteEnabled(false);
        properties.setMaxConcurrentTasks(1);
        properties.setMaxQueuedTasks(1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var retrievalCalls = new AtomicInteger();
        when(retrieval.retrieve(anyString(), anyString())).thenAnswer(call -> {
            if (retrievalCalls.incrementAndGet() == 1) {
                entered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
            }
            return evidence();
        });
        var workers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var client = new ControlledClient();
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("configured-model");
        var chat = new RagChatService(db.tasks, retrieval, new RagPromptBuilder(properties, db.json),
                new com.documind.rag.history.RagHistoryStore(db.jdbc, db.transactions), new com.documind.rag.service.QueryTermNormalizer(db.jdbc),
                new com.documind.rag.service.QueryRewriteService(properties, db.json), db.json, client,
                models, properties, workers, scheduler);
        runtimes.add(new Runtime(chat, client, workers, scheduler));
        try {
            var first = chat.start("alice", db.request("blocked-retrieval"));
            await(entered);
            var queued = chat.start("alice", db.request("cancel-queued"));
            assertEquals(1, workers.getQueue().size());
            chat.stop("alice", queued.registration().taskId());
            assertEquals(0, workers.getQueue().size());
            assertEquals("CANCELLED", db.status(queued.registration().taskId()));
            var replacement = chat.start("alice", db.request("replacement"));
            assertEquals("RUNNING", db.status(replacement.registration().taskId()));
            assertEquals(1, workers.getQueue().size());
            chat.stop("alice", replacement.registration().taskId());
            chat.stop("alice", first.registration().taskId());
            assertEquals(0, workers.getQueue().size());
            assertEquals(0, client.calls.get());
        } finally { release.countDown(); }
    }

    @Test void shutdownDuringRegistrationCannotStartAModelAfterClose() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var gated = mock(ChatTaskService.class, org.mockito.AdditionalAnswers.delegatesTo(db.tasks));
        doAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return db.tasks.begin(call.getArgument(0), call.getArgument(1));
        }).when(gated).begin(anyString(), any());
        var workers = Executors.newSingleThreadExecutor();
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        var submitter = Executors.newSingleThreadExecutor();
        var client = new ControlledClient();
        var properties = new RagChatProperties();
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("configured-model");
        var chat = new RagChatService(gated, retrieval, new RagPromptBuilder(properties, db.json),
                new com.documind.rag.history.RagHistoryStore(db.jdbc, db.transactions), new com.documind.rag.service.QueryTermNormalizer(db.jdbc),
                new com.documind.rag.service.QueryRewriteService(properties, db.json), db.json, client,
                models, properties, workers, scheduler);
        runtimes.add(new Runtime(chat, client, workers, scheduler));
        try {
            var admitted = submitter.submit(() -> chat.start("alice", db.request("closing-registration")));
            await(entered);
            chat.close();
            release.countDown();
            admitted.get(5, TimeUnit.SECONDS);
            assertEquals("FAILED", state().status());
            assertEquals(0, client.calls.get());
            assertEquals(1, db.count("t_chat_task"));
        } finally {
            release.countDown();
            submitter.shutdownNow();
            assertTrue(submitter.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test void brokenResponseCancelsModelAndPersistsDisconnectedState() throws Exception {
        var client = new ControlledClient();
        client.deltas = new String[0];
        client.block = true;
        client.lateDelta = true;
        var runtime = runtime(client);
        var broken = new MappingJackson2HttpMessageConverter(db.json) {
            @Override protected void writeInternal(Object object, Type type, HttpOutputMessage output) throws IOException {
                if (object instanceof RagEvents.Delta) throw new IOException("test connection closed");
                super.writeInternal(object, type, output);
            }
        };
        var mvc = MockMvcBuilders.standaloneSetup(new RagChatController(db.catalog, runtime.chat))
                .setMessageConverters(new StringHttpMessageConverter(StandardCharsets.UTF_8), broken).build();
        var result = mvc.perform(post("/rag/v3/chat").contentType(MediaType.APPLICATION_JSON)
                        .content(db.json.writeValueAsBytes(db.request("disconnected"))))
                .andExpect(request().asyncStarted()).andReturn();
        await(client.entered);
        client.release.countDown();
        await(client.exited);
        result.getAsyncResult(5000);
        assertEquals("FAILED", state().status());
        assertEquals("DISCONNECTED", errorCode(taskId()));
        assertEquals("迟到结果", db.content(state().messageId()));
        await(client.cancelled);
    }

    @Test void closeCancelsInFlightCallAndRejectsNewWork() throws Exception {
        var client = new ControlledClient();
        client.deltas = new String[]{"已有片段"};
        client.block = true;
        var runtime = runtime(client);
        var response = runtime.postChat(db.request("close"));
        await(client.entered);
        runtime.chat.close();
        await(client.cancelled);
        await(client.exited);
        var events = runtime.events(response);
        assertEquals(List.of("meta", "message", "error"), names(events));
        assertEquals("FAILED", state().status());
        assertEquals("已有片段", db.content(state().messageId()));
        assertThrows(ClientException.class, () -> runtime.chat.start("alice", db.request("after-close")));
        assertEquals(1, db.count("t_chat_task"));
    }
}
