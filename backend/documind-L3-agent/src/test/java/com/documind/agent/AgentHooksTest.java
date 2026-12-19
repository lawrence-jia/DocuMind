package com.documind.agent;

import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.config.RagChatProperties;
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
    private final AgentEvidence evidence = new AgentEvidence(retrieval, pipeline, config);
    private final AgentHooks hooks = new AgentHooks(store, evidence, json);
    private final ExecutionContext ctx = ExecutionContext.newBuilder().setStep(1).setRunId("run").build();
    private final AgentTask task = new AgentTask(turn(), "session");

    static AgentChat.Turn turn() {
        return new AgentChat.Turn("task", "conversation", "user", "latency", List.of("a", "b", "a"),
                new ChatAttachmentService.Context("", List.of()), System.currentTimeMillis() + 60000);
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
        hooks.context(ctx, question());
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

    private Messages question() {
        return Messages.newBuilder().addItems(ChatMessage.newBuilder()
                .setRole(ChatMessage.Role.USER).setContent(turn().question())).build();
    }

    @Test void noBusinessMaterialLeavesKeelInControl() {
        var start = hooks.start(ctx, Question.newBuilder().setQuery("latency").build());
        var builtin = start.getToolsList().stream().filter(t -> t.getName().equals("propose_memory")).findFirst().orElseThrow();
        assertTrue(builtin.getSchemaJson().isEmpty());
        assertEquals(Action.CONTINUE, hooks.context(ctx, question()).getAction());
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(ctx, "guess [来源1]").getAnswer());
    }

    @Test void hooksOnlyEnrichTheCurrentUserMessage() {
        var original = Messages.newBuilder()
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.SYSTEM).setContent("instructions"))
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.USER).setContent("earlier".repeat(2000)))
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.ASSISTANT).setContent("prior answer"))
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.SYSTEM).setContent("[长期记忆]\n{\"语言\":\"中文\"}"))
                .addItems(question().getItems(0))
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.ASSISTANT)
                        .addToolCalls(Call.newBuilder().setId("op").setName("search")))
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.TOOL).setToolCallId("op").setContent("found"))
                .build();
        var files = new ChatAttachmentService.Context("[{\"file\":\"audit.txt\",\"content\":\"176 ms\"}]", List.of());
        task.turn = new AgentChat.Turn("task","conv","user","latency",List.of("a"),files,turn().deadline());
        task.hits.add(hit("a", "latency 200 ms"));
        var messages = hooks.context(ctx, original).getMessages();
        assertEquals(original, messages.toBuilder().setItems(4, original.getItems(4)).build());
        String content = messages.getItems(4).getContent();
        assertTrue(content.startsWith("latency\n") && content.contains("176 ms") && content.contains("200 ms"));
        assertFalse(content.contains("prior answer") || content.contains("长期记忆"));
        assertEquals(messages, hooks.context(ctx, original).getMessages());
    }

    @Test void onlyThePresentedSnapshotCanBeCited() {
        task.hits.add(hit("a", "latency 200 ms ".repeat(1800)));
        var input = hooks.context(ctx, question()).getMessages();
        var snapshot = evidence.snapshot(task);
        assertEquals(task.snapshot, snapshot.id());
        assertTrue(input.getItems(0).getContent().contains(snapshot.contexts().get(0)));
        assertTrue(AgentHooks.cited("200 ms [来源1]", snapshot));
        for (var answer : List.of("[来源1]", "200", "200 [来源0]", "200 [来源1][来源2]", "200 [来源1]【来源72】"))
            assertFalse(AgentHooks.cited(answer, snapshot), answer);
        task.hits.clear();
        task.hits.add(hit("b", "new evidence"));
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(ctx, "stale [来源1]").getAnswer());
        assertTrue(task.sources.isEmpty());
    }

    @Test void deletedSourcesAreRejectedAtFinalization() throws Exception {
        task.hits.add(hit("a", "old"));
        hooks.context(ctx, question());
        when(retrieval.revalidate(anyList(), anyList(), any(), any())).thenReturn(List.of());
        var result = hooks.finish(ctx, "stale [来源1]");
        assertEquals(config.getFallbackFixedMessage(), result.getAnswer());
        assertTrue(task.sources.isEmpty());
        assertTrue(task.hits.isEmpty());
    }
}
