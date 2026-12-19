package com.documind.agent;

import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.RagEvidence;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.retrieval.RetrievalPipeline;
import com.documind.rag.service.AgentChat;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.hook.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.documind.rag.retrieval.RetrievalPipeline.Quality.SUFFICIENT;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentHooksTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final AgentStore store = mock(AgentStore.class);
    private final RagChatProperties config = new RagChatProperties();
    private final RagRetrievalService retrieval = mock(RagRetrievalService.class);
    private final RetrievalPipeline pipeline = mock(RetrievalPipeline.class);
    private final AgentEvidence evidence = new AgentEvidence(retrieval, pipeline, new RagPromptBuilder(config, json), config);
    private final AgentHooks hooks = new AgentHooks(store, evidence, json);
    private final ExecutionContext ctx = ExecutionContext.newBuilder().setStep(1).setRunId("run").build();
    private final AgentTask task = new AgentTask(turn(), "session");

    static AgentChat.Turn turn() {
        return new AgentChat.Turn("task", "conversation", "user", "latency", List.of("a", "b", "a"),
                null, List.of(), new ChatAttachmentService.Context("", List.of()), System.currentTimeMillis() + 60000);
    }

    private RagEvidence.Vector hit(String kb, String body) {
        return new RagEvidence.Vector(new Hit("chunk", "doc", kb, body, .1, "Manual", "txt"));
    }

    @BeforeEach void setup() {
        when(store.forHook(any(), anyBoolean())).thenReturn(task);
        when(retrieval.revalidate(anyList(), anyList(), any(), any())).thenAnswer(c -> List.copyOf(c.getArgument(1)));
        when(pipeline.judgeEvidence(anyString(), any())).thenReturn(SUFFICIENT);
    }

    @Test void onlySelectedKbsAreSearchedAndEarlierHitsSurviveFollowUps() throws Exception {
        var earlier = hit("a", "latency 200 ms");
        var updated = hit("b", "latency 120 ms");
        task.hits.add(earlier);
        when(retrieval.retrieveRouted(anyList(), any(), anyList(), isNull(), isNull(), any())).thenReturn(List.of(updated));
        var search = hooks.tool("search");
        var call = Call.newBuilder().setName("search").setArgumentsJson("{\"query\":\"new latency\"}").build();
        search.execute(ctx, call);
        search.execute(ctx, call);
        var targets = List.of(new RagRetrievalService.Target("a", List.of("new latency"), 8),
                new RagRetrievalService.Target("b", List.of("new latency"), 8));
        verify(retrieval).retrieveRouted(eq(targets), any(), anyList(), isNull(), isNull(), eq(task.asOf));
        assertEquals(List.of(updated, earlier), task.hits);
        assertEquals(1, task.queries.size());
        verifyNoInteractions(pipeline);
    }

    @Test void closeReadingOnlyAcceptsPresentedReferencesAndVerbatimExcerpts() throws Exception {
        var body = "a".repeat(3000) + "needle" + "b".repeat(3000);
        task.hits.add(hit("a", body));
        hooks.context(ctx, Messages.getDefaultInstance());
        evidence.execute(task, "read", json.readTree("{\"source\":2}"));
        evidence.execute(task, "read", json.readTree("{\"source\":1,\"focus\":\"invented\"}"));
        assertTrue(task.excerpts.isEmpty());
        evidence.execute(task, "read", json.readTree("{\"source\":1,\"focus\":\"needle\"}"));
        var snapshot = evidence.snapshot(task);
        var quote = snapshot.citations().get(0).snippet();
        assertTrue(quote.contains("needle") && body.contains(quote));
        assertEquals(1200, quote.length());
        evidence.assess(task, snapshot);
        evidence.assess(task, snapshot);
        verify(pipeline).judgeEvidence("latency", snapshot);
    }

    @Test void oldKeelHistoryIsRemovedAndCurrentToolCallsRemainPaired() throws Exception {
        var original = Messages.newBuilder()
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.USER).setContent("old history"))
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.ASSISTANT).setContent("old response"))
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.USER).setContent("latency"))
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.ASSISTANT).setContent("private scratch")
                        .addToolCalls(Call.newBuilder().setId("op").setName("search")))
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.TOOL).setToolCallId("op").setContent("found"))
                .build();
        var messages = hooks.context(ctx, original).getMessages();
        assertFalse(messages.toString().contains("old history") || messages.toString().contains("private scratch"));
        assertEquals("op", messages.getItems(2).getToolCalls(0).getId());
        assertEquals("op", messages.getItems(3).getToolCallId());
    }

    @Test void longHistoryCannotDisplaceTheCurrentQuestionOrDetachCitations() throws Exception {
        var original = turn();
        var huge = "stale".repeat(8000);
        var pair = List.of(new com.documind.repository.chat.ChatMessage(com.documind.repository.chat.ChatMessage.Role.USER, huge),
                new com.documind.repository.chat.ChatMessage(com.documind.repository.chat.ChatMessage.Role.ASSISTANT, huge));
        task.turn = new AgentChat.Turn("task","conversation","user","latency",original.kbIds(),huge,
                pair,original.attachments(),original.deadline());
        config.setMaxInputBytes(12000);
        task.hits.add(hit("a", "latency 200 ms ".repeat(1800)));
        var input = hooks.context(ctx, Messages.getDefaultInstance()).getMessages();
        assertTrue(input.getSerializedSize() < 12000);
        assertFalse(input.toString().contains("stale"));
        var snapshot = evidence.snapshot(task);
        assertEquals(task.snapshot, snapshot.id());
        assertTrue(input.getItems(1).getContent().contains(snapshot.contexts().get(0)));
        assertTrue(AgentHooks.cited("200 ms [来源1]", snapshot));
        for (var answer : List.of("[来源1]", "200", "200 [来源0]", "200 [来源1][来源2]", "200 [来源1]【来源72】"))
            assertFalse(AgentHooks.cited(answer, snapshot), answer);
    }

    @Test void deletedSourcesAreRejectedAtFinalization() throws Exception {
        task.hits.add(hit("a", "old"));
        hooks.context(ctx, Messages.getDefaultInstance());
        when(retrieval.revalidate(anyList(), anyList(), any(), any())).thenReturn(List.of());
        var result = hooks.finish(ctx, "stale [来源1]");
        assertEquals(config.getFallbackFixedMessage(), result.getAnswer());
        assertTrue(task.sources.isEmpty());
        assertTrue(task.hits.isEmpty());
        assertFalse(task.needsAnswer);
    }

    @Test void noEarlyAnswerAndNoLoopAfterTheLastToolRound() throws Exception {
        var skip = hooks.inspect(ctx, ModelResult.newBuilder().setContent("I know").build());
        assertEquals("search", skip.getModel().getToolCalls(0).getName());
        var last = ctx.toBuilder().setStep(3).build();
        assertEquals(Action.CONTINUE, hooks.inspect(last, ModelResult.newBuilder().setContent("guess").build()).getAction());
        assertEquals(Action.TERMINATE, hooks.inspect(last, skip.getModel()).getAction());
        assertTrue(task.needsAnswer);
        task.prepareAnswer();
        assertEquals("task-final", task.requestId());
        assertEquals(0, hooks.start(ctx, Question.newBuilder().setQuery("latency").build()).getToolsCount());
        assertThrows(IllegalStateException.class, () -> evidence.execute(task, "read", json.createObjectNode()));
    }
}
