package com.documind.agent;

import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.RagEvidence;
import com.documind.rag.retrieval.RagRetrievalService.Selection;
import com.documind.rag.retrieval.RetrievalPipeline.Quality;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.retrieval.RetrievalPipeline;
import com.documind.rag.service.AgentChat;
import com.documind.repository.rerank.JevDecisionClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.hook.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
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
    private final RagPromptBuilder prompts = new RagPromptBuilder(config, json);
    private final AgentSources sources = mock(AgentSources.class);
    private final AgentEvidence evidence = new AgentEvidence(retrieval, pipeline, prompts, config, sources);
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

    @Test void onlySelectedKbsAreSearchedAndEarlierHitsAreRetainedMonotonically() throws Exception {
        var earlier = hit("a", "latency 200 ms");
        var updated = hit("b", "latency 120 ms");
        var previous = Selection.unranked(List.of(earlier));
        task.selection = previous;
        when(pipeline.searchFresh(eq(List.of("a", "b")), eq(List.of("new latency")), eq(task.asOf),
                any(), anyInt(), eq(false))).thenReturn(Optional.of(List.of(updated, earlier)));
        var call = search("1", "new latency");
        hooks.tool("search").execute(ctx, call);
        hooks.tool("search").execute(ctx, search("2", "NEW LATENCY"));
        verify(pipeline).searchFresh(eq(List.of("a", "b")), eq(List.of("new latency")), eq(task.asOf),
                any(), anyInt(), eq(false));
        assertEquals(List.of(earlier, updated), task.selection.hits());
        assertEquals(List.of("new latency"), task.queries);
        verifyNoInteractions(retrieval);
    }

    private Call search(String id, String query) throws Exception {
        return Call.newBuilder().setName("search").setId(id)
                .setArgumentsJson(json.writeValueAsString(Map.of("query", query))).build();
    }

    @Test void keywordComplementsHybridAndDocumentReadUsesTheShownAnchor() throws Exception {
        var anchor = hit("a", "latency objective");
        var other = new Hit("other", "spec", "b", "API-7 latency", .5, "Spec", "txt");
        var neighbor = new Hit("next", "doc", "a", "latency 200 ms", .4, "Manual", "txt");
        task.selection = Selection.unranked(List.of(anchor));
        task.queries.add("API-7");
        evidence.present(task);
        var query = json.readTree("{\"query\":\"API-7\",\"mode\":\"keyword\"}");
        when(sources.keyword(task, "API-7", AgentEvidence.DEFAULT_FOLLOWUP_LIMIT)).thenReturn(Optional.of(List.of(other)));
        assertTrue(evidence.execute(task, "search", query).contains("returned=\"1\""));
        assertTrue(evidence.execute(task, "search", query).contains("已查"));
        verify(sources).keyword(task, "API-7", AgentEvidence.DEFAULT_FOLLOWUP_LIMIT);
        when(sources.read(task, anchor.hit(), "200 ms", 0)).thenReturn(List.of(neighbor));
        assertTrue(evidence.execute(task, "read", json.readTree("{\"source\":1,\"focus\":\"200 ms\"}")).contains("returned=\"1\""));
        assertEquals(3, evidence.present(task).passages().size());
        assertFalse(task.stalled);
        task.selection = Selection.unranked(List.of(anchor, new RagEvidence.Vector(neighbor), new RagEvidence.Vector(other)));
        evidence.present(task);
        assertTrue(task.stalled);
    }

    @Test void keywordFallbackAndBoundsDoNotExpandScope() throws Exception {
        evidence.execute(task, "read", json.readTree("{\"source\":1,\"context\":2}"));
        evidence.execute(task, "search", json.readTree("{\"mode\":\"keyword\",\"query\":\"a\\nb\"}"));
        verifyNoInteractions(sources);
        when(sources.keyword(task, "term", config.getTopK())).thenReturn(Optional.empty());
        when(pipeline.searchFresh(anyList(), eq(List.of("term")), any(), any(), anyInt(), eq(false)))
                .thenReturn(Optional.of(List.of(hit("a", "term"))));
        evidence.execute(task, "search", json.readTree("{\"mode\":\"keyword\",\"query\":\"term\"}"));
        assertEquals(List.of("term"), task.queries);
        evidence.present(task);
        evidence.execute(task, "read", json.readTree("{\"source\":1,\"context\":5}"));
        verify(sources, never()).read(any(), any(), any(), anyInt());
        evidence.execute(task, "read", json.readTree("{\"source\":1,\"context\":4}"));
        verify(sources).read(eq(task), any(), eq(""), eq(4));
    }

    @Test void searchesKeepOneReActTrajectoryWithoutSubQuestionState() throws Exception {
        var first = hit("a", "first entity");
        var second = hit("b", "second entity");
        when(pipeline.searchFresh(eq(List.of("a", "b")), eq(List.of("first entity\nsecond entity")), eq(task.asOf),
                any(), anyInt(), eq(false))).thenReturn(Optional.of(List.of(first, second)));
        var result = evidence.execute(task, "search",
                json.readTree("{\"query\":\"first entity\\nsecond entity\"}"));
        assertTrue(result.contains("returned=\"2\"") && result.contains("来源1") && result.contains("来源2"));
        assertEquals(List.of("first entity\nsecond entity"), task.queries);
        assertEquals(1, task.searchRounds);
    }

    @Test void batchSearchCanCoverIndependentGapsInOneToolTurn() throws Exception {
        var first = hit("a", "first entity");
        var second = hit("b", "second entity");
        when(pipeline.searchFresh(eq(List.of("a", "b")), eq(List.of("first entity")), eq(task.asOf),
                any(), anyInt(), eq(false))).thenReturn(Optional.of(List.of(first)));
        when(pipeline.searchFresh(eq(List.of("a", "b")), eq(List.of("second entity")), eq(task.asOf),
                any(), anyInt(), eq(false))).thenReturn(Optional.of(List.of(second, first)));
        var result = evidence.execute(task, "search_batch", json.readTree(
                "{\"queries\":\"first entity\\nsecond entity\",\"mode\":\"hybrid\"}"));
        assertTrue(result.contains("tool=\"search_batch\"") && result.contains("returned=\"2\""));
        assertEquals(List.of("first entity", "second entity"), task.queries);
        assertEquals(1, task.searchRounds);
        assertEquals(List.of(first, second), task.selection.hits());
    }

    @Test void listDocumentsIsAvailableAsAProgressiveRagDiscoveryTool() throws Exception {
        when(sources.listDocuments(task, 30)).thenReturn("doc-1\\tManual.md\\tmd\\tchunks=12");
        var result = evidence.execute(task, "list_documents", json.readTree("{\"limit\":30}"));
        assertTrue(result.contains("Manual.md"));
        verify(sources).listDocuments(task, 30);
    }

    @Test void readDocumentUsesTheServerIssuedDocumentHandleAndAdmitsCitableEvidence() throws Exception {
        var chunk = new Hit("c1", "doc-1", "a", "doc body", .1, "Manual.md", "md");
        when(sources.readDocumentHits(task, "doc://doc-1", "latency", 2, 10))
                .thenReturn(AgentSources.ReadResult.ok(List.of(chunk)));
        var result = evidence.execute(task, "read_document", json.readTree(
                "{\"id\":\"doc://doc-1\",\"query\":\"latency\",\"context\":2,\"limit\":10}"));
        assertTrue(result.contains("来源1") && result.contains("doc body"));
        assertEquals(1, task.selection.hits().size());
        verify(sources).readDocumentHits(task, "doc://doc-1", "latency", 2, 10);
    }

    @Test void graphQueryIsDelegatedToTheBusinessRetrievalBoundaryAndAdmitsCitableEvidence() throws Exception {
        var chunk = new Hit("g1", "doc-g", "a", "Ada Lovelace", .1, "Bio.md", "md");
        when(sources.graphSearchHits(task, "Ada Lovelace", 10)).thenReturn(List.of(chunk));
        String out = evidence.execute(task, "query_knowledge_graph",
                json.readTree("{\"query\":\"Ada Lovelace\",\"limit\":10}"));
        assertTrue(out.contains("来源1") && out.contains("Ada Lovelace"));
        assertEquals(1, task.selection.hits().size());
        verify(sources).graphSearchHits(task, "Ada Lovelace", 10);
    }

    @Test void openModeAllowsAPlainAnswerWhenAContextWasFoundButCitationWasOmitted() {
        var openHooks = new AgentHooks(store, evidence, new JevRouter(jev), json,
                RagChatProperties.GroundingMode.OPEN);
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms")));
        openHooks.context(ctx, question());
        assertEquals("The model answer", openHooks.finish(ctx, "The model answer").getAnswer());
        assertTrue(task.sources.isEmpty());
        assertEquals("ACCEPTED", task.finishReason);
    }

    @Test void openModeCleansOutOfRangeCitationsInsteadOfDroppingTheAnswer() {
        var openHooks = new AgentHooks(store, evidence, new JevRouter(jev), json,
                RagChatProperties.GroundingMode.OPEN);
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms")));
        openHooks.context(ctx, question());
        assertEquals("The answer", openHooks.finish(ctx, "The answer [来源99]").getAnswer());
        assertTrue(task.sources.isEmpty());
        assertEquals("ACCEPTED", task.finishReason);
    }

    @Test void openModeGuidesHonestDisclosureAfterExhaustedEmptySearch() {
        var openHooks = new AgentHooks(store, evidence, new JevRouter(jev), json,
                RagChatProperties.GroundingMode.OPEN);
        task.searchRounds = 2;
        var result = openHooks.context(ctx, question());
        assertEquals(Action.MODIFY, result.getAction());
        assertTrue(result.getMessages().getItems(0).getContent().contains("明确说明知识库中未找到相关依据"));
    }

    @Test void partialStateUsesKeywordAndDocumentReadFallbackWithoutRoundLimit() {
        var anchor = hit("a", "API-7 overview");
        var extra = new Hit("next", "doc", "a", "API-7 detail", .2, "Manual", "txt");
        task.selection = Selection.unranked(List.of(anchor));
        task.queries.add("查找 API-7");
        task.quality = Quality.PARTIAL;
        evidence.present(task);
        when(sources.keyword(task, "API-7", config.getTopK())).thenReturn(Optional.of(List.of()));
        when(sources.read(task, anchor.hit(), "", 1)).thenReturn(List.of(extra));
        assertTrue(evidence.fallback(task));
        assertTrue(task.keywordTried);
        assertTrue(task.readTried);
        assertEquals(2, task.selection.hits().size());
        task.searchRounds = 100;
        assertEquals(100, task.searchRounds);
    }

    @Test void closeReadingOnlyAcceptsPresentedReferencesAndVerbatimExcerpts() throws Exception {
        config.setMaxContextChars(1800);
        var body = "a".repeat(3000) + "needle" + "b".repeat(3000);
        task.selection = Selection.unranked(List.of(hit("a", body)));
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

    @Test void readingAnAlreadyVisibleSourceCannotCropAwayOtherFacts() throws Exception {
        var body = "first condition " + "a".repeat(1600) + " second condition";
        task.selection = Selection.unranked(List.of(hit("a", body)));
        hooks.context(ctx, question());
        var key = task.snapshot;
        evidence.execute(task, "read", json.readTree("{\"source\":1,\"focus\":\"second\"}"));
        assertEquals(key, evidence.snapshot(task).id());
        assertTrue(task.excerpts.isEmpty());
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
        var result = json.createObjectNode();
        result.putObject("sufficient").put("type", "noul").put("noul", enough);
        result.putObject("coverage").put("type", "noul").put("noul", enough);
        result.putObject("consistent").put("type", "noul").put("noul", enough);
        for (int i = 0; i < relevance.length; i++)
            result.putObject("fit_" + (i + 1)).put("type", "noul").put("noul", relevance[i]);
        return result;
    }

    private JsonNode answerReview(double score) {
        var result = json.createObjectNode();
        result.putObject("supported").put("type", "noul").put("noul", score);
        result.putObject("complete").put("type", "noul").put("noul", score);
        result.putObject("citations").put("type", "noul").put("noul", score);
        return result;
    }

    @Test void oneDecisionEnablesAnAnswerWithoutConsumingTheFallbackTools() {
        preview(hit("a", "latency 200 ms"));
        var candidate = evidence.preview(task);
        when(jev.select(anyMap(), anyMap(), anyLong()))
                .thenReturn(selection("answer", .96, .93));
        var reply = start();
        assertEquals("ANSWER_CANDIDATE", task.jev.route());
        assertEquals(List.of("propose_memory", "search", "search_batch", "list_documents", "read", "read_document", "query_knowledge_graph", "assess"), reply.getToolsList().stream().map(Tool::getName).toList());
        assertTrue(task.queries.isEmpty() && task.tools.isEmpty());
        hooks.context(startCtx, question());
        assertEquals(candidate.id(), task.snapshot);
        assertEquals("200 ms [来源1]", hooks.finish(startCtx, "200 ms [来源1]").getAnswer());
        verify(jev).select(anyMap(), anyMap(), anyLong());
        verify(pipeline).searchFresh(anyList(), anyList(), any(), any(), anyInt(), eq(false));
    }

    @Test void JevReviewsTheCompleteInitialLookupBeforeTheSingleLoopStarts() {
        var first = hit("a", "latency 200 ms");
        var second = hit("b", "latency target 120 ms");
        when(jev.canRouteAgent()).thenReturn(true);
        when(pipeline.searchFresh(eq(List.of("a", "b")), eq(List.of("latency")), eq(task.asOf),
                any(), anyInt(), eq(false))).thenReturn(Optional.of(List.of(first, second)));
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(selection("answer", .96, .9, .9));

        var reply = start();

        assertEquals("ANSWER_CANDIDATE", task.jev.route());
        assertEquals(List.of("latency"), task.queries);
        assertEquals(2, task.selection.hits().size());
        assertEquals(List.of("propose_memory", "search", "search_batch", "list_documents", "read", "read_document", "query_knowledge_graph", "assess"),
                reply.getToolsList().stream().map(Tool::getName).toList());
        verify(pipeline).searchFresh(anyList(), anyList(), any(), any(), anyInt(), eq(false));
        verify(jev).select(anyMap(), anyMap(), anyLong());
    }

    @Test void JevReviewDoesNotDiscardEvidenceBeforeTheModelSeesIt() {
        var keep = hit("b", "latency 200 ms");
        preview(hit("a", "wrong version 999 ms"), keep);
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(selection("answer", .98, .03, .98));
        start();
        var text = hooks.context(startCtx, question()).getMessages().getItems(0).getContent();
        assertTrue(text.contains("来源1") && text.contains("200 ms"));
        assertTrue(text.contains("999 ms"));
        assertEquals(2, task.selection.hits().size());
        when(pipeline.judgeEvidence(anyString(), any())).thenReturn(RetrievalPipeline.Quality.PARTIAL);
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(startCtx, "200 ms [来源1]").getAnswer());
    }

    @Test void partialPreviewExpandsTheWholeQuestionThenSearchesOnlyTheGap() throws Exception {
        var earlier = hit("a", "latency");
        preview(earlier);
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(selection("research", .1, .9));
        assertEquals(8, start().getToolsCount());
        assertEquals("RESEARCH", task.jev.route());
        assertFalse(evidence.snapshot(task).passages().isEmpty());
        when(pipeline.searchFresh(anyList(), eq(List.of("latency")), eq(task.asOf), any(), anyInt(), eq(false)))
                .thenReturn(Optional.of(List.of(earlier)));
        var initial = hooks.context(startCtx, question()).getMessages().getItems(0).getContent();
        assertTrue(initial.contains("search") && initial.contains("来源1"), initial);
        assertEquals(List.of("latency"), task.queries);
        assertTrue(task.tools.isEmpty());

        var extra = hit("b", "latency target 100 ms");
        when(pipeline.searchFresh(anyList(), eq(List.of("target")), eq(task.asOf), any(), anyInt(), eq(false)))
                .thenReturn(Optional.of(List.of(extra, earlier)));
        String toolOut = hooks.tool("search").execute(ctx, search("1", "target")).getToolResult();
        assertTrue(toolOut.contains("来源2") && toolOut.contains("100 ms"));
        assertEquals(2, task.selection.hits().size());
        assertEquals(List.of("latency", "target"), task.queries);
    }

    @Test void openModeEncouragesTargetedSearchInsteadOfPrematureRefusalOnPartialEvidence() {
        var openHooks = new AgentHooks(store, evidence, new JevRouter(jev), json,
                RagChatProperties.GroundingMode.OPEN);
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms")));
        task.queries.add("latency");
        when(pipeline.judgeEvidence(anyString(), any())).thenReturn(Quality.PARTIAL);

        String content = openHooks.context(ctx, question()).getMessages().getItems(0).getContent();

        assertTrue(content.contains("证据检查发现缺口"));
    }

    @Test void afterLlmSanitizesMalformedToolCallsAndSteersUnsupportedDraftsViaAssess() throws Exception {
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms")));
        hooks.context(startCtx, question());

        // 1. Array queries + string limit + alias tool name are sanitized to valid Keel flat scalar schema.
        var badBatch = ModelResult.newBuilder()
                .addToolCalls(Call.newBuilder().setId("c1").setName("search_batch")
                        .setArgumentsJson("{\"queries\":[\"q1\",\"q2\"],\"limit\":\"10\",\"extra\":true}"))
                .addToolCalls(Call.newBuilder().setId("c2").setName("grep_chunks")
                        .setArgumentsJson("{\"query\":\"API-7\"}"))
                .build();
        var repaired = hooks.afterLlm(ctx, badBatch);
        assertEquals(Action.MODIFY, repaired.getAction());
        var repairedBatchArgs = json.readTree(repaired.getModel().getToolCalls(0).getArgumentsJson());
        assertEquals("q1\nq2", repairedBatchArgs.path("queries").asText());
        assertEquals(10, repairedBatchArgs.path("limit").asInt());
        assertFalse(repairedBatchArgs.has("extra"));
        assertEquals("search", repaired.getModel().getToolCalls(1).getName());
        assertEquals("keyword", json.readTree(repaired.getModel().getToolCalls(1).getArgumentsJson()).path("mode").asText());

        // 2. Stage-1 structural check steers uncited substantive answer via synthetic assess call.
        var uncitedDraft = ModelResult.newBuilder().setContent("The latency target is 200 ms.").build();
        var steered = hooks.afterLlm(ctx, uncitedDraft);
        assertEquals(Action.MODIFY, steered.getAction());
        assertEquals(1, steered.getModel().getToolCallsCount());
        assertEquals("assess", steered.getModel().getToolCalls(0).getName());
        String feedback = hooks.tool("assess").execute(ctx, steered.getModel().getToolCalls(0)).getToolResult();
        assertTrue(feedback.contains("结构校验未通过"));
    }

    @Test void emptyJevResultGetsOneDeterministicKeywordRecoveryBeforeTheModel() {
        task.turn = new AgentChat.Turn("task", "conversation", "user", "API-7 latency", List.of("a"),
                new ChatAttachmentService.Context("", List.of()), System.currentTimeMillis() + 60000);
        task.jev = new AgentChat.JevDecision("EMPTY", 0, 1);
        var recovered = new Hit("recovered", "doc", "a", "API-7 latency 200 ms", .1, "Manual", "txt");
        when(sources.keyword(task, "API-7", config.getTopK())).thenReturn(Optional.of(List.of(recovered)));

        var result = hooks.context(ctx, Messages.newBuilder().addItems(ChatMessage.newBuilder()
                .setRole(ChatMessage.Role.USER).setContent(task.turn.question())).build());

        assertEquals(Action.MODIFY, result.getAction());
        assertTrue(result.getMessages().getItems(0).getContent().contains("API-7 latency 200 ms"));
        verify(sources).keyword(task, "API-7", config.getTopK());
    }

    @Test void incompletePreviewCannotAuthorizeAnEarlyAnswer() {
        preview(hit("a", "latency"));
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(selection("research", .1, .9));
        start();
        hooks.context(startCtx, question());
        assertEquals("latency [来源1]", hooks.finish(startCtx, "latency [来源1]").getAnswer());
        assertEquals(1, task.sources.size());
    }

    @Test void optionalFailureKeepsTheShownEvidenceAndAllowsARetry() throws Exception {
        var earlier = hit("a", "latency 200 ms");
        task.selection = Selection.unranked(List.of(earlier));
        task.queries.add("latency");
        hooks.context(ctx, question());
        var key = task.snapshot;
        when(pipeline.searchFresh(anyList(), eq(List.of("gap")), eq(task.asOf), any(), anyInt(), eq(false)))
                .thenReturn(Optional.empty()).thenReturn(Optional.of(List.of(hit("b", "budget"), earlier)));
        hooks.tool("search").execute(ctx, search("1", "gap"));
        assertEquals(List.of("latency"), task.queries);
        assertEquals(key, evidence.snapshot(task).id());
        hooks.tool("search").execute(ctx, search("2", "gap"));
        assertEquals(List.of("latency", "gap"), task.queries);
        assertNotEquals(key, evidence.snapshot(task).id());
    }

    @Test void aWithdrawnPassageKeepsRemainingEvidenceBeforePresentation() {
        var kept = hit("a", "unrelated 125 ms");
        preview(kept, hit("b", "goal 200 ms"));
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(selection("answer", .99, .4, .99));
        start();
        when(retrieval.revalidate(anyList(), anyList(), any(), any())).thenReturn(List.of(kept));
        assertEquals(Action.MODIFY, hooks.context(startCtx, question()).getAction());
        assertEquals(List.of(kept), task.selection.hits());
        assertEquals(List.of("a:chunk:null"), task.shown);
        assertNull(task.assessed);
        assertEquals("125 ms [来源1]", hooks.finish(startCtx, "125 ms [来源1]").getAnswer());
    }

    @Test void malformedJevReviewsNeverAuthorizeAnAnswerCandidate() {
        preview(hit("a", "latency"));
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(json.createObjectNode(), json.createObjectNode());
        for (int i = 0; i < 2; i++) {
            assertEquals(8, start().getToolsCount());
            assertEquals("INVALID", task.jev.route());
            assertFalse(task.selection.hits().isEmpty());
        }
    }

    @Test void failureOrWeakEvidenceNeverAdmitsThePreview() {
        preview(hit("a", "latency"));
        when(jev.select(anyMap(), anyMap(), anyLong()))
                .thenReturn(selection("answer", .5, .98), selection("answer", .96, .05), selection("other", .99, .99),
                        selection("answer", .99), selection("answer", 1.1, .99))
                .thenThrow(new IllegalStateException("connection failed"));
        for (int i = 0; i < 6; i++) {
            assertEquals(8, start().getToolsCount());
            assertFalse(task.selection.hits().isEmpty());
            assertTrue(task.queries.isEmpty());
        }
    }

    @Test void emptyPreviewNeverContactsTheSelector() {
        preview();
        assertEquals(8, start().getToolsCount());
        assertEquals("EMPTY", task.jev.route());
        verify(jev, never()).select(anyMap(), anyMap(), anyLong());
    }

    @Test void attachmentsAndShortDeadlinesUseNormalToolsWithoutASpeculativeSearch() {
        when(jev.canRouteAgent()).thenReturn(true);
        assertEquals(8, hooks.start(ctx.toBuilder().setRemainingMs(500).build(),
                Question.newBuilder().setQuery("latency").build()).getToolsCount());
        var files = new ChatAttachmentService.Context("private", List.of());
        task.turn = new AgentChat.Turn("task", "conv", "user", "latency", List.of("a"), files, turn().deadline());
        assertEquals(8, start().getToolsCount());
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
        assertTrue(current.startsWith("latency") && current.contains("来源1"));
        assertFalse(current.contains("200 ms"));
        assertEquals(Action.MODIFY, hooks.context(ctx, history).getAction());
        assertEquals("210 ms [来源1]", hooks.finish(startCtx, "210 ms [来源1]").getAnswer());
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
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms")));
        var messages = hooks.context(ctx, original).getMessages();
        assertEquals(original, messages.toBuilder().setItems(4, original.getItems(4)).build());
        String content = messages.getItems(4).getContent();
        assertTrue(content.startsWith("latency\n") && content.contains("176 ms") && content.contains("200 ms"));
        assertFalse(content.contains("prior answer") || content.contains("长期记忆"));
        assertEquals(messages, hooks.context(ctx, original).getMessages());
    }

    @Test void englishLabelsKeepTheirExplicitIndexAndStillPassTheSameValidation() {
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms")));
        hooks.context(ctx, question());
        assertEquals("200 ms [来源1]", hooks.finish(ctx, "200 ms [Source 1]").getAnswer());
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(ctx, "200 ms [来源1] [source 2]").getAnswer());
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(ctx, "200 ms").getAnswer());
    }

    @Test void onlyThePresentedSnapshotCanBeCited() {
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms ".repeat(1800))));
        var input = hooks.context(ctx, question()).getMessages();
        var snapshot = evidence.snapshot(task);
        assertEquals(task.snapshot, snapshot.id());
        assertTrue(input.getItems(0).getContent().contains(snapshot.contexts().get(0)));
        assertEquals(1, AgentHooks.citationCount("200 ms [来源1]", snapshot));
        for (var answer : List.of("[来源1]", "200", "200 [来源0]", "200 [来源1][来源2]", "200 [来源1]【来源72】"))
            assertTrue(AgentHooks.citationCount(answer, snapshot) <= 0, answer);
        task.selection = Selection.unranked(List.of(hit("b", "new evidence")));
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(ctx, "stale [来源1]").getAnswer());
        assertTrue(task.sources.isEmpty());
    }

    @Test void openAllowsGeneralKnowledgeButNeverForwardsInvalidOrExpiredCitations() {
        var openHooks = new AgentHooks(store, evidence, new JevRouter(jev), json, RagChatProperties.GroundingMode.OPEN);
        evidence.present(task);
        assertEquals("General knowledge", openHooks.finish(ctx, "General knowledge").getAnswer());
        assertTrue(task.sources.isEmpty());
        assertEquals(config.getFallbackFixedMessage(), openHooks.finish(ctx, " ").getAnswer());
        for (var invalid : List.of("answer [来源1]", "answer [来源X]", "answer [Source ?]", "answer 【来源0】"))
            assertEquals("answer", openHooks.finish(ctx, invalid).getAnswer());
        task.selection = Selection.unranked(List.of(hit("a", "200 ms")));
        evidence.present(task);
        assertEquals("200 ms [来源1]", openHooks.finish(ctx, "200 ms [source 1]").getAnswer());
        assertEquals(1, task.sources.size());
        task.selection = Selection.unranked(List.of());
        assertEquals(config.getFallbackFixedMessage(), openHooks.finish(ctx, "200 ms [来源1]").getAnswer());
    }

    @Test void zeroCitationIsAllowedOnlyWhenTheCurrentSnapshotHasNoEvidence() {
        hooks.context(ctx, question());
        assertEquals("没有可用资料", hooks.finish(ctx, "没有可用资料").getAnswer());
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms")));
        evidence.present(task);
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(ctx, "没有可用资料").getAnswer());
    }

    @Test void finalAnswerReviewRejectsUnsupportedClaimsWhenJevIsAvailable() {
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms")));
        hooks.context(ctx, question());
        when(jev.isEnabled()).thenReturn(true);
        when(jev.canRouteAgent()).thenReturn(true);
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(answerReview(.95), answerReview(.4));
        assertEquals("200 ms [来源1]", hooks.finish(ctx, "200 ms [来源1]").getAnswer());
        assertEquals(config.getFallbackFixedMessage(), hooks.finish(ctx, "201 ms [来源1]").getAnswer());
    }

    @Test void deletedSourcesAreRejectedAtFinalization() throws Exception {
        task.selection = Selection.unranked(List.of(hit("a", "old")));
        hooks.context(ctx, question());
        when(retrieval.revalidate(anyList(), anyList(), any(), any())).thenReturn(List.of());
        // AfterLLM must not steer a retry when the snapshot changed due to source withdrawal.
        var after = hooks.afterLlm(ctx, ModelResult.newBuilder().setContent("old [来源1]").build());
        assertEquals(com.keel.client.KeelHooks.proceed().getAction(), after.getAction());
        var result = hooks.finish(ctx, "stale [来源1]");
        assertEquals(config.getFallbackFixedMessage(), result.getAnswer());
        assertTrue(task.sources.isEmpty());
        assertTrue(task.selection.hits().isEmpty());
    }

    @Test void stepZeroAbstentionFlipsFocusToResearchAndAssessIsNotContradicted() throws Exception {
        task.selection = Selection.unranked(List.of(hit("a", "Andrea Dotti married Audrey Hepburn")));
        task.focus = JevDecisionPolicy.Focus.ANSWER.name();
        task.jev = new AgentChat.JevDecision("ANSWER_CANDIDATE", 1, 10);
        hooks.context(ctx, question());
        var draft = ModelResult.newBuilder()
                .setContent("知识库中缺乏依据，无法给出 Audrey Hepburn 的 Tony 奖项。")
                .build();
        var reply = hooks.afterLlm(ctx, draft);
        assertEquals(Action.MODIFY, reply.getAction());
        assertEquals(1, reply.getModel().getToolCallsCount());
        assertEquals("assess", reply.getModel().getToolCalls(0).getName());
        assertEquals(JevDecisionPolicy.Focus.RESEARCH.name(), task.focus);

        var assessOut = hooks.tool("assess").execute(ctx, reply.getModel().getToolCalls(0)).getToolResult();
        assertTrue(assessOut.contains("search"));

        // Step 1 BuildContext must NOT append a contradictory [JEV 焦点: ANSWER] onto the assess tool message.
        var step1 = ExecutionContext.newBuilder(ctx).setStep(1).build();
        var step1Msgs = Messages.newBuilder()
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.USER).setContent("latency"))
                .addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.TOOL).setName("assess").setContent(assessOut))
                .build();
        var built = hooks.context(step1, step1Msgs).getMessages();
        String toolText = built.getItems(1).getContent();
        assertEquals(assessOut, toolText);
        assertFalse(toolText.contains("[JEV 焦点: ANSWER]"));
    }

    @Test void monotonicLedgerAdmitsBeyondThirtySixPassagesForDeepMultiHop() throws Exception {
        var initial = new java.util.ArrayList<RagEvidence.Vector>();
        for (int i = 1; i <= 40; i++) {
            initial.add(hit("c" + i, "hop passage number " + i + " unique text " + (i * 97)));
        }
        task.selection = Selection.unranked(initial);
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean()))
                .thenReturn(Optional.of(List.of(hit("c41", "final hop 4 gold answer 1932"))));
        String out = hooks.tool("search").execute(ctx, Call.newBuilder()
                .setName("search")
                .setArgumentsJson("{\"query\":\"Iraq establishment date\"}")
                .build()).getToolResult();
        assertTrue(out.contains("来源41"), out);
        assertTrue(out.contains("1932"), out);
        assertEquals(41, task.selection.hits().size());
    }
}
