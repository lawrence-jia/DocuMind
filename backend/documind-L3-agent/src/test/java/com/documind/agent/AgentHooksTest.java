package com.documind.agent;

import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.retrieval.RagEvidence;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.retrieval.RetrievalPipeline;
import com.documind.rag.service.AgentChat;
import com.documind.repository.rerank.JevDecisionClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.keel.hook.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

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
    private final JevDecisionClient jev = mock(JevDecisionClient.class);
    private final AgentHooks hooks = new AgentHooks(store, evidence, new JevRouter(jev), json);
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

    private final ExecutionContext startCtx = ExecutionContext.newBuilder().setRunId("run").setRemainingMs(20_000).build();

    private HookReply start() {
        return hooks.start(startCtx, Question.newBuilder().setQuery(task.turn.question()).build());
    }

    private void preview(RagEvidence.Vector... hits) {
        when(jev.canRouteAgent()).thenReturn(true);
        when(retrieval.preview(eq(List.of("a", "b")), eq("latency"), eq(4), any(), eq(task.asOf)))
                .thenReturn(List.of(hits));
    }

    private JsonNode selection(String choice, double enough, double... relevance) {
        double p = "answer".equals(choice) ? .98 : .02;
        var result = json.createObjectNode();
        result.putObject("select").put("type", "choice").put("choice", choice).put("confidence", .95)
                .putObject("probabilities").put("answer", p).put("research", 1 - p);
        result.putObject("enough").put("type", "noul").put("noul", enough);
        for (int i = 0; i < relevance.length; i++)
            result.putObject("fit_" + (i + 1)).put("type", "noul").put("noul", relevance[i]);
        return result;
    }

    @Test void oneDecisionEnablesAnAnswerWithoutConsumingTheFallbackTools() {
        preview(hit("a", "latency 200 ms"));
        var candidate = evidence.preview(task);
        when(jev.select(eq(Map.of("query", "latency", "passages", candidate.contexts())), anyMap(), eq(3000L)))
                .thenReturn(selection("answer", .96, .93));
        var reply = start();
        assertEquals("ANSWER", task.jev.route());
        assertEquals(List.of("propose_memory", "search", "read"), reply.getToolsList().stream().map(Tool::getName).toList());
        assertTrue(task.queries.isEmpty() && task.tools.isEmpty());
        hooks.context(startCtx, question());
        assertEquals(candidate.id(), task.snapshot);
        assertEquals("200 ms [来源1]", hooks.finish(startCtx, "200 ms [来源1]").getAnswer());
        verify(jev).select(anyMap(), anyMap(), anyLong());
        verifyNoInteractions(pipeline);
    }

    @Test void reducedViewIsRenumberedAndMustPassItsOwnStrictAssessment() {
        var keep = hit("b", "latency 200 ms");
        preview(hit("a", "wrong version 999 ms"), keep);
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(selection("answer", .98, .03, .98));
        start();
        var text = hooks.context(startCtx, question()).getMessages().getItems(0).getContent();
        assertTrue(text.contains("来源1") && text.contains("200 ms"));
        assertFalse(text.contains("来源2") || text.contains("999 ms"));
        assertEquals(List.of(keep), task.hits);
        when(pipeline.judgeEvidence(anyString(), any())).thenReturn(RetrievalPipeline.Quality.PARTIAL);
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(startCtx, "200 ms [来源1]").getAnswer());
        verify(pipeline).judgeEvidence(eq("latency"), any());
    }

    @Test void usefulPartialEvidenceRetainsAllToolsAndTheSameQueryCanStillBeSearched() throws Exception {
        preview(hit("a", "latency"));
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(selection("research", .1, .9));
        assertEquals(4, start().getToolsCount());
        assertEquals("SUPPLEMENT", task.jev.route());
        assertEquals(1, task.hits.size());
        assertEquals(Action.CONTINUE, hooks.context(startCtx, question()).getAction());
        assertTrue(task.shown.isEmpty());
        assertTrue(evidence.snapshot(task).passages().isEmpty());

        var extra = hit("b", "latency target 100 ms");
        when(retrieval.retrieveRouted(anyList(), any(), anyList(), isNull(), isNull(), any())).thenReturn(List.of(extra));
        evidence.execute(task, "search", json.readTree("{\"query\":\"latency\"}"));
        assertEquals(Action.MODIFY, hooks.context(ctx, question()).getAction());
        assertEquals(2, task.shown.size());
        verify(retrieval).retrieveRouted(anyList(), any(), anyList(), isNull(), isNull(), eq(task.asOf));
    }

    @Test void incompletePreviewCannotAuthorizeAnEarlyAnswer() {
        preview(hit("a", "latency"));
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(selection("research", .1, .9));
        start();
        hooks.context(startCtx, question());
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(startCtx, "latency [来源1]").getAnswer());
        assertTrue(task.sources.isEmpty());
    }

    @Test void aWithdrawnPassageInvalidatesTheWholePreviewBeforePresentation() {
        var kept = hit("a", "unrelated 125 ms");
        preview(kept, hit("b", "goal 200 ms"));
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(selection("answer", .99, .4, .99));
        start();
        when(retrieval.revalidate(anyList(), anyList(), any(), any())).thenReturn(List.of(kept));
        assertEquals(Action.CONTINUE, hooks.context(startCtx, question()).getAction());
        assertTrue(task.hits.isEmpty() && task.shown.isEmpty());
        assertNull(task.assessed);
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(startCtx, "125 ms [来源1]").getAnswer());
    }

    @Test void confidenceAndDistributionMustAgreeWithTheSelectedRoute() {
        preview(hit("a", "latency"));
        var low = selection("answer", .99, .99);
        var invalid = low.deepCopy();
        var forged = low.deepCopy();
        var types = low.deepCopy();
        ((ObjectNode) low.path("select")).put("confidence", .25);
        ((ObjectNode) invalid.at("/select/probabilities")).put("research", .70);
        ((ObjectNode) forged.path("select")).put("choice", "research");
        ((ObjectNode) types.path("fit_1")).put("noul", "0.99");
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(low, invalid, forged, types);
        for (String expected : List.of("ABSTAIN", "INVALID", "INVALID", "INVALID")) {
            assertEquals(4, start().getToolsCount());
            assertEquals(expected, task.jev.route());
            assertTrue(task.hits.isEmpty());
        }
    }

    @Test void failureOrWeakEvidenceNeverAdmitsThePreview() {
        preview(hit("a", "latency"));
        when(jev.select(anyMap(), anyMap(), anyLong()))
                .thenReturn(selection("answer", .5, .98), selection("answer", .96, .05), selection("other", .99, .99),
                        selection("answer", .99), selection("answer", 1.1, .99))
                .thenThrow(new IllegalStateException("connection failed"));
        for (int i = 0; i < 6; i++) {
            assertEquals(4, start().getToolsCount());
            assertTrue(task.hits.isEmpty() && task.quality == null && task.queries.isEmpty());
        }
    }

    @Test void emptyPreviewNeverContactsTheSelector() {
        preview();
        assertEquals(4, start().getToolsCount());
        assertEquals("EMPTY", task.jev.route());
        verify(jev, never()).select(anyMap(), anyMap(), anyLong());
    }

    @Test void attachmentsAndShortDeadlinesUseNormalToolsWithoutASpeculativeSearch() {
        when(jev.canRouteAgent()).thenReturn(true);
        assertEquals(4, hooks.start(ctx.toBuilder().setRemainingMs(500).build(),
                Question.newBuilder().setQuery("latency").build()).getToolsCount());
        var files = new ChatAttachmentService.Context("private", List.of());
        task.turn = new AgentChat.Turn("task", "conv", "user", "latency", List.of("a"), files, turn().deadline());
        assertEquals(4, start().getToolsCount());
        verifyNoInteractions(retrieval);
        verify(jev, never()).select(anyMap(), anyMap(), anyLong());
    }

    @Test void cancellationDuringDecisionNeverSavesARunOrFallsBack() {
        preview(hit("a", "latency"));
        when(jev.select(anyMap(), anyMap(), anyLong())).thenThrow(new CancellationException());
        assertThrows(CancellationException.class, this::start);
        verify(store, never()).save(any());
    }

    private Messages question() {
        return Messages.newBuilder().addItems(ChatMessage.newBuilder()
                .setRole(ChatMessage.Role.USER).setContent(turn().question())).build();
    }

    @Test void finalStepRequestsAnAnswerEvenIfNoEvidenceWasFound() {
        var finalStep = ctx.toBuilder().setStep(3).build();
        var last = hooks.context(finalStep, question()).getMessages().getItems(0);
        assertTrue(last.getContent().startsWith("latency") && last.getContent().contains("禁止再调用工具"));
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(finalStep, "no evidence").getAnswer());
    }

    @Test void noBusinessMaterialLeavesKeelInControl() {
        var start = hooks.start(ctx, Question.newBuilder().setQuery("latency").build());
        var builtin = start.getToolsList().stream().filter(t -> t.getName().equals("propose_memory")).findFirst().orElseThrow();
        assertTrue(builtin.getSchemaJson().isEmpty());
        assertEquals(Action.CONTINUE, hooks.context(ctx, question()).getAction());
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(ctx, "guess [来源1]").getAnswer());
    }

    @Test void aFollowUpWithoutEvidenceRequestsFreshLookupWithoutCopyingHistory() {
        preview(hit("a", "latency"));
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(selection("research", .1, .05));
        start();
        var history = Messages.newBuilder()
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.USER).setContent("earlier"))
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.ASSISTANT).setContent("200 ms [来源1]"))
                .addItems(question().getItems(0)).build();
        var result = hooks.context(startCtx, history);
        assertEquals(Action.MODIFY, result.getAction());
        var messages = result.getMessages();
        assertEquals(history, messages.toBuilder().setItems(2, history.getItems(2)).build());
        var current = messages.getItems(2).getContent();
        assertTrue(current.startsWith("latency") && current.contains("search"));
        assertFalse(current.contains("200 ms") || current.contains("[来源1]"));
        assertEquals(Action.CONTINUE, hooks.context(ctx, history).getAction());
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(startCtx, "210 ms [来源1]").getAnswer());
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

    @Test void englishLabelsKeepTheirExplicitIndexAndStillPassTheSameValidation() {
        task.hits.add(hit("a", "latency 200 ms"));
        hooks.context(ctx, question());
        assertEquals("200 ms [来源1]", hooks.finish(ctx, "200 ms [Source 1]").getAnswer());
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(ctx, "200 ms [来源1] [source 2]").getAnswer());
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(ctx, "200 ms").getAnswer());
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
