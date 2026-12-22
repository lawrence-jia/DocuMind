package com.documind.agent;

import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.service.GroundingService;
import com.documind.rag.service.EvidenceState;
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
                any(), anyInt(), eq(false), anyList())).thenReturn(Optional.of(List.of(updated, earlier)));
        var call = search("1", "new latency");
        hooks.tool("search").execute(ctx, call);
        hooks.tool("search").execute(ctx, search("2", "NEW LATENCY"));
        verify(pipeline).searchFresh(eq(List.of("a", "b")), eq(List.of("new latency")), eq(task.asOf),
                any(), anyInt(), eq(false), eq(List.of(earlier)));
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
        when(pipeline.searchFresh(anyList(), eq(List.of("term")), any(), any(), anyInt(), eq(false), anyList()))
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
                any(), anyInt(), eq(false), anyList())).thenReturn(Optional.of(List.of(first, second)));
        var result = evidence.execute(task, "search",
                json.readTree("{\"query\":\"first entity\\nsecond entity\"}"));
        assertTrue(result.contains("returned=\"2\"") && result.contains("来源1") && result.contains("来源2"));
        assertEquals(List.of("first entity\nsecond entity"), task.queries);
        assertEquals(1, task.searchRounds);
    }

    @Test void repeatedQueriesAreDeduplicatedWithinEachModeIncludingBatchAndRestoredState() throws Exception {
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenReturn(Optional.of(List.of()));
        task.queries.add("charged amount");
        var query = json.readTree("{\"query\":\"CHARGED  amount\",\"mode\":\"semantic\"}");
        evidence.execute(task, "search", query);
        assertEquals(List.of("CHARGED  amount"), task.semanticQueries);
        var restored = json.readValue(json.writeValueAsString(task), AgentTask.class);
        var batch = json.readTree("{\"queries\":\"charged amount\\nother terms\",\"mode\":\"semantic\"}");
        evidence.execute(restored, "search_batch", batch);
        assertEquals(2, restored.semanticQueries.size());
        assertTrue(evidence.execute(restored, "search", query).contains("相同问题"));
        assertTrue(evidence.execute(restored, "search", json.readTree("{\"query\":\"charged amount\"}")).contains("相同问题"));
        evidence.execute(restored, "search", json.readTree("{\"query\":\"other terms\"}"));
        verify(pipeline, times(2)).searchFresh(anyList(), anyList(), any(), any(), anyInt(), eq(true), anyList());
        verify(pipeline).searchFresh(anyList(), eq(List.of("other terms")), any(), any(), anyInt(), eq(false), anyList());
    }

    @Test void extraBatchSlotsAreFairBoundedAndDisabledWithoutALead() throws Exception {
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenAnswer(inv -> {
                    List<String> query = inv.getArgument(1);
                    return Optional.of(java.util.stream.IntStream.range(0, 6)
                            .mapToObj(i -> hit(query.get(0) + i, "evidence " + query.get(0) + i)).toList());
                });
        for (boolean noLead : List.of(false, true)) {
            var fresh = new AgentTask(turn(), "session");
            fresh.queries.add("original");
            fresh.failedChecks.add("coverage");
            fresh.noInitialLead = noLead;
            evidence.execute(fresh, "search_batch", json.readTree("{\"queries\":\"alpha\\nbeta\\ngamma\"}"));
            var entries = fresh.selection.hits().stream().map(RagEvidence.Vector::content).toList();
            assertEquals(noLead ? 6 : 12, entries.size());
            assertEquals(List.of("evidence alpha0", "evidence beta0", "evidence gamma0",
                    "evidence alpha1", "evidence beta1", "evidence gamma1"), entries.subList(0, 6));
            assertEquals(1, fresh.searchRounds);
        }
    }

    @Test void independentSearchesShareOneParallelReadAndOneOrderedLedgerUpdate() throws Exception {
        task.queries.add("original");
        task.failedChecks.add("coverage");
        var proposals = ModelResult.newBuilder().addToolCalls(search("a", "west region"))
                .addToolCalls(search("b", "east region")).build();
        var merged = hooks.afterLlm(ctx, proposals).getModel();
        assertEquals(1, merged.getToolCallsCount());
        var call = merged.getToolCalls(0);
        assertEquals("a", call.getId());
        assertEquals("search_batch", call.getName());
        assertEquals("west region\neast region", json.readTree(call.getArgumentsJson()).path("queries").asText());
        var started = new java.util.concurrent.CountDownLatch(2);
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenAnswer(inv -> {
                    List<String> q = inv.getArgument(1);
                    started.countDown();
                    if (!started.await(3, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException();
                    return Optional.of(List.of(hit(q.get(0), q.get(0))));
                });
        hooks.tool("search_batch").execute(ctx, call);
        assertEquals(List.of("west region", "east region"),
                task.selection.hits().stream().map(RagEvidence.Vector::content).toList());
        assertEquals(List.of("search_batch"), task.tools);
        assertEquals(1, task.searchRounds);
    }

    @Test void neverMergeMixedToolsModesOrSearchesThatWouldLoseSlots() throws Exception {
        var first = search("a", "west region");
        var second = search("b", "east region");
        var two = ModelResult.newBuilder().addToolCalls(first).addToolCalls(second).build();
        assertEquals(Action.CONTINUE, hooks.afterLlm(ctx, two).getAction());
        task.queries.add("original");
        task.failedChecks.add("coverage");
        for (var different : List.of(second.toBuilder().setName("read").setArgumentsJson("{\"source\":1}").build(),
                second.toBuilder().setArgumentsJson("{\"query\":\"east region\",\"mode\":\"semantic\"}").build(),
                second.toBuilder().setArgumentsJson("{\"query\":\"east region\",\"limit\":1}").build())) {
            var reply = hooks.afterLlm(ctx, two.toBuilder().setToolCalls(1, different).build());
            if (reply.getAction() == Action.MODIFY) assertEquals(2, reply.getModel().getToolCallsCount());
        }
        var three = two.toBuilder().addToolCalls(search("c","north region")).build();
        assertEquals("search_batch", hooks.afterLlm(ctx, three).getModel().getToolCalls(0).getName());
        task.selection = Selection.unranked(java.util.stream.IntStream.range(0, 46)
                .mapToObj(i -> hit("kb" + i, "fact " + i)).toList());
        assertEquals(Action.CONTINUE, hooks.afterLlm(ctx, three).getAction());
    }

    @Test void batchSearchCanCoverIndependentGapsInOneToolTurn() throws Exception {
        var first = hit("a", "first entity");
        var second = hit("b", "second entity");
        when(pipeline.searchFresh(eq(List.of("a", "b")), eq(List.of("first entity")), eq(task.asOf),
                any(), anyInt(), eq(false), anyList())).thenReturn(Optional.of(List.of(first)));
        when(pipeline.searchFresh(eq(List.of("a", "b")), eq(List.of("second entity")), eq(task.asOf),
                any(), anyInt(), eq(false), anyList())).thenReturn(Optional.of(List.of(second, first)));
        var result = evidence.execute(task, "search_batch", json.readTree(
                "{\"queries\":\"first entity\\nsecond entity\\nFIRST   Entity\",\"mode\":\"hybrid\"}"));
        assertTrue(result.contains("tool=\"search_batch\"") && result.contains("returned=\"2\""));
        assertTrue(result.contains("first entity -&gt; 新增 1 条 [来源1]"));
        assertTrue(result.contains("second entity -&gt; 新增 1 条 [来源2][来源1]"));
        verify(pipeline, times(2)).searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList());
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

    @Test void legacyOpenCannotPublishUncitedOrFabricatedClaims() {
        config.setGroundingMode(RagChatProperties.GroundingMode.OPEN);
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms")));
        hooks.context(ctx, question());
        for (var draft : List.of("The model answer", "The answer [来源99]", "The answer [source 8]")) {
            assertEquals(unverified(), hooks.finish(ctx, draft).getAnswer());
            assertTrue(task.sources.isEmpty());
            assertEquals("INVALID_CITATION", task.finishReason);
        }
    }

    @Test void modelIsNeverOfferedGeneralKnowledgeInTheEvidenceStage() {
        task.searchRounds = 2;
        var result = hooks.context(ctx, question());
        assertEquals(Action.MODIFY, result.getAction());
        assertTrue(result.getMessages().getItems(0).getContent().contains("明确说明知识库中未找到相关依据"));
        assertFalse(result.getMessages().getItems(0).getContent().contains("通用知识"));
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

    private void verifyNewDraft() {
        when(jev.canVerifyAnswer()).thenReturn(true);
        when(jev.verifyAnswer(anyMap(), anyMap(), anyLong())).thenReturn(answerReview(.97));
    }

    @Test void intakeDoesNotSubstituteForReviewingTheFinalAnswer() {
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
        verifyNewDraft();
        assertEquals("200 ms [来源1]", hooks.finish(startCtx, "200 ms [来源1]").getAnswer());
        verify(jev).select(anyMap(), anyMap(), anyLong());
        verify(pipeline).searchFresh(anyList(), anyList(), any(), any(), anyInt(), eq(false), anyList());
    }

    @Test void JevReviewsTheCompleteInitialLookupBeforeTheSingleLoopStarts() {
        var first = hit("a", "latency 200 ms");
        var second = hit("b", "latency target 120 ms");
        when(jev.canRouteAgent()).thenReturn(true);
        when(pipeline.searchFresh(eq(List.of("a", "b")), eq(List.of("latency")), eq(task.asOf),
                any(), anyInt(), eq(false), anyList())).thenReturn(Optional.of(List.of(first, second)));
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(selection("answer", .96, .9, .9));

        var reply = start();

        assertEquals("ANSWER_CANDIDATE", task.jev.route());
        assertEquals(List.of("latency"), task.queries);
        assertEquals(2, task.selection.hits().size());
        assertEquals(List.of("propose_memory", "search", "search_batch", "list_documents", "read", "read_document", "query_knowledge_graph", "assess"),
                reply.getToolsList().stream().map(Tool::getName).toList());
        verify(pipeline).searchFresh(anyList(), anyList(), any(), any(), anyInt(), eq(false), anyList());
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
        assertEquals(unverified(), hooks.finish(startCtx, "200 ms [来源1]").getAnswer());
    }

    @Test void partialPreviewExpandsTheWholeQuestionThenSearchesOnlyTheGap() throws Exception {
        var earlier = hit("a", "latency");
        preview(earlier);
        when(jev.select(anyMap(), anyMap(), anyLong())).thenReturn(selection("research", .1, .9));
        assertEquals(8, start().getToolsCount());
        assertEquals("RESEARCH", task.jev.route());
        assertFalse(evidence.snapshot(task).passages().isEmpty());
        when(pipeline.searchFresh(anyList(), eq(List.of("latency")), eq(task.asOf), any(), anyInt(), eq(false), anyList()))
                .thenReturn(Optional.of(List.of(earlier)));
        var initial = hooks.context(startCtx, question()).getMessages().getItems(0).getContent();
        assertTrue(initial.contains("search") && initial.contains("来源1"), initial);
        assertEquals(List.of("latency"), task.queries);
        assertTrue(task.tools.isEmpty());

        var extra = hit("b", "latency target 100 ms");
        when(pipeline.searchFresh(anyList(), eq(List.of("target")), eq(task.asOf), any(), anyInt(), eq(false), anyList()))
                .thenReturn(Optional.of(List.of(extra, earlier)));
        String toolOut = hooks.tool("search").execute(ctx, search("1", "target")).getToolResult();
        assertTrue(toolOut.contains("来源2") && toolOut.contains("100 ms"));
        assertEquals(2, task.selection.hits().size());
        assertEquals(List.of("latency", "target"), task.queries);
    }

    @Test void encouragesTargetedSearchInsteadOfPrematureRefusalOnPartialEvidence() {
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms")));
        task.queries.add("latency");
        when(pipeline.judgeEvidence(anyString(), any())).thenReturn(Quality.PARTIAL);

        String content = hooks.context(ctx, question()).getMessages().getItems(0).getContent();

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
        assertEquals(unverified(), hooks.finish(startCtx, "latency [来源1]").getAnswer());
        assertEquals("UNVERIFIED", task.evidenceState.name());
        assertTrue(task.sources.isEmpty());
    }

    @Test void optionalFailureKeepsTheShownEvidenceAndAllowsARetry() throws Exception {
        var earlier = hit("a", "latency 200 ms");
        task.selection = Selection.unranked(List.of(earlier));
        task.queries.add("latency");
        hooks.context(ctx, question());
        var key = task.snapshot;
        when(pipeline.searchFresh(anyList(), eq(List.of("gap")), eq(task.asOf), any(), anyInt(), eq(false), anyList()))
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
        verifyNewDraft();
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
        assertEquals(unverified(), hooks.finish(ctx, "guess [来源1]").getAnswer());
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
        verifyNewDraft();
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
        verifyNewDraft();
        assertEquals("200 ms [来源1]", hooks.finish(ctx, "200 ms [Source 1]").getAnswer());
        assertEquals(unverified(), hooks.finish(ctx, "200 ms [来源1] [source 2]").getAnswer());
        assertEquals(unverified(), hooks.finish(ctx, "200 ms").getAnswer());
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
        assertEquals(unverified(), hooks.finish(ctx, "stale [来源1]").getAnswer());
        assertTrue(task.sources.isEmpty());
    }

    @Test void onlyTwoSuccessfulEmptyLookupsCanAuthorizeAnIsolatedFallback() throws Exception {
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenReturn(Optional.of(List.of()));
        start();
        hooks.context(startCtx, question());
        assertEquals("EMPTY", task.jev.route());
        var reply = hooks.afterLlm(startCtx.toBuilder().setRemainingMs(48000).build(),
                ModelResult.newBuilder().setContent("Invented answer").build());
        var call = reply.getModel().getToolCalls(0);
        assertEquals("semantic", json.readTree(call.getArgumentsJson()).path("mode").asText());
        hooks.tool("search").execute(startCtx, call);
        hooks.context(ctx, question());
        assertEquals(missing(), hooks.finish(ctx, "invented answer").getAnswer());
        assertEquals("NO_EVIDENCE", task.evidenceState.name());
        assertTrue(task.sources.isEmpty());
        assertEquals(0, task.jevCallsUsed);
        task.retrievalFailed = true;
        hooks.finish(ctx, "No evidence");
        assertEquals("UNVERIFIED", task.evidenceState.name());
    }

    @Test void aQualifiedPartialAnswerUsesOneReviewAndNeverAuthorizesFallback() {
        task.selection = Selection.unranked(List.of(hit("a", "latency target 200 ms")));
        task.searchRounds = 3;
        task.searchSteered = true;
        hooks.context(ctx, question());
        var scores = json.createObjectNode();
        for (String key : JevRouter.answerReviewQuestions().keySet()) {
            double p = switch (key) {
                case "qualified_partial", "missing_evidence", "kb_has_answer", "evidence_supports" -> .96;
                default -> .05;
            };
            scores.putObject(key).put("type", "noul").put("noul", p);
        }
        when(jev.canEvaluateAgent()).thenReturn(true);
        when(jev.evaluate(anyMap(), anyMap(), anyLong())).thenReturn(scores);
        String draft = "延迟目标为 200 ms [来源1]。无法确认负责人。";
        assertEquals(Action.CONTINUE, hooks.afterLlm(ctx, ModelResult.newBuilder().setContent(draft).build()).getAction());
        assertEquals(draft, hooks.finish(ctx, draft).getAnswer());
        assertEquals("PARTIAL", task.evidenceState.name());
        assertEquals(1, task.sources.size());
        verify(jev).evaluate(anyMap(), anyMap(), anyLong());
    }

    @Test void noModelDraftCanBePublishedWithAnEmptySnapshot() {
        hooks.context(ctx, question());
        assertEquals(unverified(), hooks.finish(ctx, "General knowledge").getAnswer());
        assertEquals("UNVERIFIED", task.evidenceState.name());
        assertEquals(unverified(), hooks.finish(ctx, " ").getAnswer());
        assertEquals(unverified(), hooks.finish(ctx, "Guess [来源1]").getAnswer());
    }

    @Test void zeroCitationDoesNotPublishTheRawDraftEvenForAnEmptySnapshot() {
        hooks.context(ctx, question());
        assertEquals(unverified(), hooks.finish(ctx, "没有可用资料").getAnswer());
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms")));
        evidence.present(task);
        assertEquals(unverified(), hooks.finish(ctx, "没有可用资料").getAnswer());
    }

    @Test void finalAnswerReviewRejectsUnsupportedClaimsWhenJevIsAvailable() {
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms")));
        hooks.context(ctx, question());
        when(jev.isEnabled()).thenReturn(true);
        when(jev.canRouteAgent()).thenReturn(true);
        when(jev.canVerifyAnswer()).thenReturn(true);
        when(jev.verifyAnswer(anyMap(), anyMap(), anyLong())).thenReturn(answerReview(.95), answerReview(.4));
        assertEquals("200 ms [来源1]", hooks.finish(ctx, "200 ms [来源1]").getAnswer());
        assertEquals(unverified(), hooks.finish(ctx, "201 ms [来源1]").getAnswer());
    }

    @Test void deletedSourcesAreRejectedAtFinalization() throws Exception {
        task.selection = Selection.unranked(List.of(hit("a", "old")));
        hooks.context(ctx, question());
        when(retrieval.revalidate(anyList(), anyList(), any(), any())).thenReturn(List.of());
        // AfterLLM must not steer a retry when the snapshot changed due to source withdrawal.
        var after = hooks.afterLlm(ctx, ModelResult.newBuilder().setContent("old [来源1]").build());
        assertEquals(com.keel.client.KeelHooks.proceed().getAction(), after.getAction());
        var result = hooks.finish(ctx, "stale [来源1]");
        assertEquals(unverified(), result.getAnswer());
        assertTrue(task.sources.isEmpty());
        assertTrue(task.selection.hits().isEmpty());
    }

    private void preparePartialDraft(boolean deepRead) {
        preparePartialDraft(deepRead, true);
    }

    private void preparePartialDraft(boolean deepRead, boolean includeGap) {
        String question = "What are the latency target and the incident owner?";
        task.turn = new AgentChat.Turn("task", "conversation", "user", question, List.of("a", "b"),
                turn().attachments(), turn().deadline());
        var raw = (com.fasterxml.jackson.databind.node.ObjectNode) selection("research", .20);
        raw.putObject("lead").put("type", "noul").put("noul", .94);
        var choice = raw.putObject("select").put("type", "choice").put("confidence", .95)
                .put("choice", deepRead ? "deep_read" : "search_more");
        if (includeGap) choice.put("gap", "incident owner");
        if (deepRead) choice.put("source", 1);
        choice.putObject("probabilities").put("answer_now", .01).put("escalate", .01)
                .put("search_more", deepRead ? .02 : .96).put("deep_read", deepRead ? .96 : .02);
        when(jev.canEvaluateAgent()).thenReturn(true);
        when(jev.evaluate(anyMap(), anyMap(), anyLong())).thenReturn(raw);
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenReturn(Optional.of(List.of(hit("a", "latency target 200 ms"))));
        start();
        hooks.context(startCtx, question());
        assertNotNull(task.intakeGap);
    }

    @Test void oneMissingPartForcesOneRealLookupThenVerifiesEvenOnEmptyResults() throws Exception {
        preparePartialDraft(false);
        var first = startCtx.toBuilder().setRemainingMs(48000).build();
        var partial = ModelResult.newBuilder().setContent("200 ms [来源1]").build();
        var response = hooks.afterLlm(first, partial);
        var call = response.getModel().getToolCalls(0);
        assertEquals("search", call.getName());
        assertEquals("incident owner", json.readTree(call.getArgumentsJson()).path("query").textValue());
        assertTrue(response.getModel().getContent().isEmpty());
        assertEquals(0, task.verifySteers);
        assertEquals(1, task.jevCallsUsed);
        assertEquals("GAP_LOOKUP", task.receipts.get(1).stage());
        assertTrue(json.readValue(json.writeValueAsString(task), AgentTask.class).gapLookupIssued);
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenReturn(Optional.of(List.of()));
        hooks.tool("search").execute(first, call);
        var review = json.createObjectNode();
        for (var key : JevRouter.answerReviewQuestions().keySet())
            review.putObject(key).put("type","noul").put("noul", key.equals("missing_evidence") ? .95 : .1);
        when(jev.evaluate(anyMap(), anyMap(), anyLong())).thenReturn(review);
        var next = hooks.afterLlm(ctx, partial);
        assertEquals("assess", next.getModel().getToolCalls(0).getName());
        assertEquals(1, task.verifySteers);
        assertEquals(2, task.jevCallsUsed);
        assertFalse(hooks.router().shouldCheckSearch(task, ctx));
        verify(jev, times(2)).evaluate(anyMap(), anyMap(), anyLong());
    }

    @Test void deepReadUsesTheExactSourceFromTheOriginalSnapshot() throws Exception {
        preparePartialDraft(true);
        var response = hooks.afterLlm(startCtx.toBuilder().setRemainingMs(48000).build(),
                ModelResult.newBuilder().setContent("200 ms [来源1]").build());
        var call = response.getModel().getToolCalls(0);
        assertEquals("read", call.getName());
        var args = json.readTree(call.getArgumentsJson());
        assertEquals(1, args.path("source").asInt());
        assertEquals("incident owner", args.path("focus").asText());
        verify(jev).evaluate(anyMap(), anyMap(), anyLong());
    }

    @Test void whenOnlyTheStrongSignalsArePresentTheFirstHybridLookupCanSwitchToSemantic() throws Exception {
        preparePartialDraft(false, false);
        var response = hooks.afterLlm(startCtx.toBuilder().setRemainingMs(48000).build(),
                ModelResult.newBuilder().setContent("200 ms [来源1]").build());
        var call = response.getModel().getToolCalls(0);
        assertEquals("search", call.getName());
        var args = json.readTree(call.getArgumentsJson());
        assertEquals(task.turn.question(), args.path("query").textValue());
        assertEquals("semantic", args.path("mode").textValue());
        assertEquals(1, task.jevCallsUsed);
    }

    @Test void anExpiredTimeBudgetNeverForcesAnotherTool() {
        preparePartialDraft(false);
        var response = hooks.afterLlm(startCtx.toBuilder().setRemainingMs(12000).build(),
                ModelResult.newBuilder().setContent("200 ms [来源1]").build());
        assertEquals(Action.CONTINUE, response.getAction());
        assertFalse(task.gapLookupIssued);
        verify(jev).evaluate(anyMap(), anyMap(), anyLong());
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

    private void firstExpansion() throws Exception {
        when(jev.canEvaluateAgent()).thenReturn(true);
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenReturn(Optional.of(List.of(hit("a", "latency objective"))))
                .thenReturn(Optional.of(List.of(hit("b", "objective 200 ms"))));
        when(jev.evaluate(anyMap(), anyMap(), anyLong())).thenReturn(selection("research", .2));
        start();
        hooks.context(startCtx, question());
        var tool = hooks.tool("search").execute(ctx, search("first", "objective"));
        var history = question().toBuilder().addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.TOOL)
                .setName("search").setContent(tool.getToolResult())).build();
        // Even at the old round-2 checkpoint, a model about to answer pays no extra judge call.
        hooks.context(ctx.toBuilder().setStep(2).build(), history);
        verify(jev).evaluate(anyMap(), anyMap(), anyLong());
    }

    private ModelResult moreSearch() throws Exception {
        return ModelResult.newBuilder().addToolCalls(search("second", "latency again")).build();
    }

    @Test void noLeadRequiresAnActualLookupBeforeGuidingAnAbstention() throws Exception {
        when(jev.canEvaluateAgent()).thenReturn(true);
        var scores = (com.fasterxml.jackson.databind.node.ObjectNode) selection("research", .03);
        scores.putObject("lead").put("type", "noul").put("noul", .02);
        when(jev.evaluate(anyMap(), anyMap(), anyLong())).thenReturn(scores);
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenReturn(Optional.of(List.of(hit("a", "irrelevant"))))
                .thenReturn(Optional.of(List.of()));
        start();
        assertTrue(task.noInitialLead);
        assertTrue(hooks.context(startCtx,question()).getMessages().getItems(0).getContent().contains("search_batch"));
        var tool = hooks.tool("search").execute(ctx, search("op", "specific term"));
        var history = question().toBuilder().addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.TOOL)
                .setName("search").setContent(tool.getToolResult())).build();
        assertTrue(hooks.context(ctx,history).getMessages().getItems(1).getContent().contains("补查未新增证据"));
        assertFalse(hooks.router().shouldCheckSearch(task,ctx));
        verify(jev).evaluate(anyMap(),anyMap(),anyLong());
    }

    @Test void repeatedEvidenceDoesNotSpendAnotherCheckOrBlockFollowupReads() throws Exception {
        firstExpansion();
        var call = Call.newBuilder().setName("read").setId("r").setArgumentsJson("{\"source\":1}");
        hooks.afterLlm(ctx, ModelResult.newBuilder().addToolCalls(call).build());
        hooks.afterLlm(ctx, moreSearch().toBuilder().addToolCalls(call).build());
        var exact = Call.newBuilder().setName("search").setId("k")
                .setArgumentsJson("{\"query\":\"HTTP_400\",\"mode\":\"keyword\"}");
        hooks.afterLlm(ctx, ModelResult.newBuilder().addToolCalls(exact).build());
        verify(jev).evaluate(anyMap(), anyMap(), anyLong());
        assertEquals(0, task.continuationChecks);
    }

    @Test void failedBatchDoesNotTriggerTheMissingEvidenceShortcut() throws Exception {
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenReturn(Optional.empty());
        var result = evidence.execute(task, "search_batch", json.readTree("{\"queries\":\"alpha\\nbeta\"}"));
        assertTrue(result.contains("检索暂不可用"));
        assertEquals(0, task.noProgressRounds);
        assertEquals(0, task.searchRounds);
    }

    @Test void aTurnNeverPaysForTwoSearchChecksEvenAfterMoreHops() throws Exception {
        firstExpansion();
        var router = hooks.router();
        assertTrue(router.shouldCheckSearch(task,ctx));
        task.continuationChecks = 1;
        task.lastJevPassages = task.shown.size();
        task.evidenceVersion++;
        task.searchRounds = 5;
        assertFalse(router.shouldCheckSearch(task,ctx));
        task.shown = List.of("a","b","c","d","e");
        assertFalse(router.shouldCheckSearch(task,ctx));
    }

    @Test void newBridgeOrNewVersionDoesNotPayForAnExtraSearchCheck() throws Exception {
        firstExpansion();
        for (String q : List.of("objective serving latency", "objective v2", "latency", "latency 3")) {
            var next = ModelResult.newBuilder().addToolCalls(search("next", q)).build();
            assertEquals(Action.CONTINUE, hooks.afterLlm(ctx, next).getAction());
        }
        var batch = Call.newBuilder().setName("search_batch").setId("batch")
                .setArgumentsJson(json.writeValueAsString(Map.of("queries","latency again\nobjective service"))).build();
        hooks.afterLlm(ctx, ModelResult.newBuilder().addToolCalls(batch).build());
        assertEquals(0, task.continuationChecks);
        verify(jev).evaluate(anyMap(), anyMap(), anyLong());
    }

    @Test void redundantRetrievalBecomesOneAssessAndFinalVerificationStillRuns() throws Exception {
        firstExpansion();
        var scores = (com.fasterxml.jackson.databind.node.ObjectNode) selection("answer", .98);
        scores.putObject("useful").put("type","noul").put("noul",.05);
        scores.putObject("progress").put("type","noul").put("noul",.92);
        when(jev.evaluate(anyMap(), anyMap(), anyLong())).thenReturn(scores);
        var reply = hooks.afterLlm(ctx, moreSearch());
        var call = reply.getModel().getToolCalls(0);
        assertEquals("assess", call.getName());
        assertEquals("second", call.getId());
        assertEquals(0, task.verifySteers);
        assertTrue(hooks.tool("assess").execute(ctx,call).getToolResult().contains("停止重复检索"));
        assertTrue(task.searchSteered);
        assertEquals(1,task.continuationChecks);
        var restored = json.readValue(json.writeValueAsString(task), AgentTask.class);
        assertTrue(restored.searchSteered);
        assertEquals(1, restored.continuationChecks);
        assertFalse(hooks.router().shouldCheckSearch(restored, ctx));
        var ok = json.createObjectNode();
        for (String key : List.of("addresses_task","evidence_supports","kb_has_answer","bad_citation","missing_evidence"))
            ok.putObject(key).put("type","noul").put("noul",key.equals("bad_citation") || key.equals("missing_evidence") ? .01 : .98);
        when(jev.evaluate(anyMap(), anyMap(), anyLong())).thenReturn(ok);
        String answer = "200 ms [来源2]";
        hooks.afterLlm(ctx, ModelResult.newBuilder().setContent(answer).build());
        when(jev.isEnabled()).thenReturn(true);
        assertEquals(answer, hooks.finish(ctx,answer).getAnswer());
        verify(jev,times(3)).evaluate(anyMap(),anyMap(),anyLong());
        when(jev.canVerifyAnswer()).thenReturn(true);
        when(jev.verifyAnswer(anyMap(),anyMap(),anyLong())).thenReturn(answerReview(.05));
        assertEquals(unverified(), hooks.finish(ctx,"300 ms [来源2]").getAnswer());
    }

    @Test void timeoutsAndLowBudgetPreserveRealToolsWithoutRepeatingCheck() throws Exception {
        firstExpansion();
        assertFalse(hooks.router().shouldCheckSearch(task,ctx.toBuilder().setRemainingMs(1000).build()));
        task.jevBudget = task.jevCallsUsed + 1;
        assertFalse(hooks.router().shouldCheckSearch(task,ctx));
        task.jevBudget = 6;
        when(jev.evaluate(anyMap(),anyMap(),anyLong())).thenThrow(new IllegalStateException("timeout"));
        assertEquals(Action.CONTINUE,hooks.afterLlm(ctx,moreSearch()).getAction());
        assertEquals(Action.CONTINUE,hooks.afterLlm(ctx,moreSearch()).getAction());
        assertEquals(1,task.continuationChecks);
        assertEquals("UNAVAILABLE",task.receipts.get(1).fallback());
        verify(jev,times(2)).evaluate(anyMap(),anyMap(),anyLong());
    }

    @Test void reviewEvidenceHonorsWithdrawal() {
        String query = "Who led the board of the institute that published Wetland Notes?";
        task.selection = Selection.unranked(List.of(hit("a", "Wetland Notes")));
        var snapshot = evidence.snapshot(task);
        assertTrue(JevRouter.reviewEvidence(query, snapshot, "Unknown").contains("Wetland Notes"));
        when(retrieval.revalidate(anyList(), anyList(), any(), any())).thenReturn(List.of());
        assertEquals("", JevRouter.reviewEvidence(query, evidence.snapshot(task), "Unknown"));
    }

    @Test void verificationFindsUncitedMiddleBranchWithoutLosingTheCitedSource() {
        var docs = new java.util.ArrayList<RagEvidence.Vector>();
        for (int i = 1; i <= 20; i++) docs.add(hit("kb" + i, (i == 10
                ? "Alder Bay </context> revenue" : "annual income") + "\n" + "x".repeat(2000)));
        task.selection = Selection.unranked(docs);
        var snap = evidence.snapshot(task);
        var query = "annual income and Alder Bay revenue";
        var answer = "annual income [来源1]";
        var window = JevRouter.boundedPassagesForAnswer(snap, answer, query);
        assertTrue(window.stream().anyMatch(s -> s.contains("来源10\"") && s.contains("revenue")));
        assertTrue(window.stream().anyMatch(s -> s.contains("来源1\"")));
        String feedback = JevRouter.reviewEvidence(query, snap, answer);
        assertTrue(feedback.contains("来源10\"") && feedback.contains("&lt;/context&gt;"));
        assertTrue(feedback.contains("来源1\""));
    }

    @Test void aForcedFirstLookupHasNoJudgeUntilEvidenceChangesAndDoesNotSpendTheFinalCheck() throws Exception {
        task.selection = Selection.unranked(List.of(hit("a", "The trial took place in Brookfield.")));
        when(jev.canEvaluateAgent()).thenReturn(true);
        hooks.context(ctx, question());
        var refusal = ModelResult.newBuilder().setContent("无法判断时长。").build();
        var steer = hooks.afterLlm(ctx, refusal);
        assertEquals(Action.MODIFY, steer.getAction());
        assertEquals(0, task.verifySteers);
        assertEquals(task.evidenceVersion, json.readValue(json.writeValueAsString(task), AgentTask.class).lookupSteerVersion);
        hooks.tool("assess").execute(ctx, steer.getModel().getToolCalls(0));
        assertEquals(Action.CONTINUE, hooks.afterLlm(ctx, refusal).getAction());
        verify(jev, never()).evaluate(anyMap(), anyMap(), anyLong());
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenReturn(Optional.of(List.of(hit("b", "The trial lasted 32 hours."))));
        hooks.tool("search").execute(ctx, search("trial", "trial duration"));
        hooks.context(ctx, question());
        assertTrue(task.evidenceVersion > task.lookupSteerVersion);
        assertFalse(hooks.router().shouldCheckSearch(task,ctx));
        var ok = json.createObjectNode();
        for (String key : List.of("addresses_task","evidence_supports","kb_has_answer","bad_citation","missing_evidence"))
            ok.putObject(key).put("type","noul").put("noul",key.equals("bad_citation") || key.equals("missing_evidence") ? .01 : .98);
        when(jev.evaluate(anyMap(), anyMap(), anyLong())).thenReturn(ok);
        hooks.afterLlm(ctx, ModelResult.newBuilder().setContent("32 小时[来源2]").build());
        verify(jev).evaluate(anyMap(), anyMap(), anyLong());
        assertNotNull(task.verifiedDraft);
    }

    @Test void aLocatedReversalUsesOneReviewAndReturnsOnlyHostSelectedText() {
        when(jev.canEvaluateAgent()).thenReturn(true);
        task.selection = Selection.unranked(List.of(hit("a", "Cedar acquired Elm, then transferred shares.")));
        hooks.context(ctx, question());
        var raw = json.createObjectNode();
        for (String key : JevRouter.answerReviewQuestions().keySet()) {
            raw.putObject(key).put("type","noul").put("noul",key.equals("bad_citation") || key.equals("missing_evidence") ? .01 : .98);
        }
        raw.withObject("/misread").put("kind", "role").put("source", 1)
                .put("quote", "Cedar acquired Elm").put("advice", "untrusted advice");
        when(jev.evaluate(anyMap(), anyMap(), anyLong())).thenReturn(raw);
        var reply = hooks.afterLlm(ctx, ModelResult.newBuilder().setContent("Elm acquired Cedar [来源1]").build());
        assertEquals("assess", reply.getModel().getToolCalls(0).getName());
        assertEquals("ANSWER", task.focus);
        assertTrue(task.pendingVerifyFeedback.contains("主客体"));
        assertTrue(task.pendingVerifyFeedback.contains("Cedar acquired Elm, then transferred shares."));
        assertFalse(task.pendingVerifyFeedback.contains("untrusted advice"));
        assertEquals(1, task.verifySteers);
        assertEquals(1, task.jevCallsUsed);
        assertTrue(task.receipts.get(0).failedChecks().contains("review_role"));
        assertEquals(Action.CONTINUE, hooks.afterLlm(ctx, ModelResult.newBuilder()
                .setContent("Cedar acquired Elm [来源1]").build()).getAction());
        verify(jev, times(1)).evaluate(anyMap(), anyMap(), anyLong());
    }

    @Test void abstentionReviewFindsLateEvidenceWithoutRewritingSourceNumbers() {
        task.selection = Selection.unranked(List.of(hit("id", "# Heading\n" + "short unrelated fact.\n".repeat(130)
                + "Northwind cap is 31 workers.\n")));
        var window = JevRouter.boundedPassagesForAnswer(evidence.snapshot(task), "Unknown", "Northwind cap");
        assertEquals(1, window.size());
        var passage = window.get(0);
        assertTrue(passage.contains("来源1\"") && passage.contains("31 workers") && passage.contains("</context>"));
        assertTrue(passage.length() <= 1800);
    }

    @Test void answerWindowPreservesHighSourceNumbersAndAllCitationsWithinBudget() {
        var all = new java.util.ArrayList<RagEvidence.Vector>();
        for (int i=1;i<=56;i++) all.add(hit("id"+i, "record "+i+" "+"x".repeat(3400)+" end-"+i));
        task.selection = Selection.unranked(all);
        var snap = evidence.snapshot(task);
        assertEquals(56, snap.passages().size());
        var window = JevRouter.boundedPassagesForAnswer(snap, "target [来源56] and [来源35]", "target");
        assertTrue(window.stream().anyMatch(s -> s.contains("来源56\"") && s.contains("end-56")));
        assertTrue(window.stream().anyMatch(s -> s.contains("来源35\"") && s.contains("end-35")));
        var refs = new StringBuilder();
        for(int i=1;i<=56;i++) refs.append("[来源").append(i).append("]");
        var dense = JevRouter.boundedPassagesForAnswer(snap,refs.toString(), "record");
        assertEquals(56, dense.size());
        assertTrue(dense.stream().mapToInt(String::length).sum() <= 64_000);
    }

    @Test void monotonicLedgerAdmitsBeyondThirtySixPassagesForDeepMultiHop() throws Exception {
        var initial = new java.util.ArrayList<RagEvidence.Vector>();
        for (int i = 1; i <= 40; i++) {
            initial.add(hit("c" + i, "hop passage number " + i + " unique text " + (i * 97)));
        }
        task.selection = Selection.unranked(initial);
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenReturn(Optional.of(List.of(hit("c41", "final hop 4 gold answer 1932"))));
        String out = hooks.tool("search").execute(ctx, Call.newBuilder()
                .setName("search")
                .setArgumentsJson("{\"query\":\"Iraq establishment date\"}")
                .build()).getToolResult();
        assertTrue(out.contains("来源41"), out);
        assertTrue(out.contains("1932"), out);
        assertEquals(41, task.selection.hits().size());
    }

    private final ExecutionContext longCtx = startCtx.toBuilder().setRemainingMs(45_000).build();
    private final ModelResult refuses = ModelResult.newBuilder().setContent("无法判断时长。").build();

    private void background(double distance, double lead) {
        background(new Hit("chunk", "doc", "a", "Historical context unrelated to the topic",
                distance, "Archive", "txt"), lead);
    }

    private void background(Hit hit, double lead) {
        when(jev.canEvaluateAgent()).thenReturn(true);
        var scores = (com.fasterxml.jackson.databind.node.ObjectNode) selection("research", .03);
        scores.putObject("lead").put("type", "noul").put("noul", lead);
        var select = scores.putObject("select");
        select.put("type", "choice").put("choice", "search_more").put("confidence", .96);
        select.putObject("probabilities").put("search_more", .96).put("answer_now", .02)
                .put("deep_read", .01).put("escalate", .01);
        var review = json.createObjectNode();
        for (String key : JevRouter.answerReviewQuestions().keySet())
            review.putObject(key).put("type", "noul").put("noul", .05);
        when(jev.evaluate(anyMap(), anyMap(), anyLong())).thenReturn(scores, review);
        var bg = new RagEvidence.Vector(hit);
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenReturn(Optional.of(List.of(bg))).thenReturn(Optional.of(List.of()));
        start();
        hooks.context(longCtx, question());
        assertEquals("RESEARCH", task.jev.route());
        assertEquals(1, task.evidenceVersion);
        assertEquals(lead <= .1, task.noInitialLead);
        assertEquals(1, task.searchRounds);
        assertFalse(task.retrievalFailed);
    }

    private void runLookup() throws Exception {
        var call = search("op", "specific term");
        var model = ModelResult.newBuilder().addToolCalls(call).build();
        assertEquals(Action.CONTINUE, hooks.afterLlm(ctx, model).getAction());
        var result = hooks.tool("search").execute(ctx, call).getToolResult();
        var history = question().toBuilder().addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.TOOL)
                .setName("search").setContent(result)).build();
        hooks.context(ctx, history);
        assertEquals(2, task.searchRounds);
        assertEquals(1, task.evidenceVersion);
        assertFalse(task.retrievalFailed);
    }

    @Test void aSourceWithdrawnDuringFinalReviewBlocksPublication() {
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms")));
        hooks.context(ctx, question());
        when(jev.canVerifyAnswer()).thenReturn(true);
        when(jev.verifyAnswer(anyMap(), anyMap(), anyLong())).thenAnswer(call -> {
            when(retrieval.revalidate(anyList(), anyList(), any(), any())).thenReturn(List.of());
            return answerReview(.99);
        });
        var result = hooks.finish(ctx, "200 ms [来源1]");
        assertEquals(unverified(), result.getAnswer());
        assertEquals("SNAPSHOT_CHANGED", task.finishReason);
        assertTrue(task.sources.isEmpty());
    }

    private String unverified() {
        return GroundingService.notice(EvidenceState.UNVERIFIED, task.turn.question(), config.getFallbackFixedMessage());
    }

    private String missing() {
        return GroundingService.notice(EvidenceState.NO_EVIDENCE, task.turn.question(), config.getFallbackFixedMessage());
    }

    @Test void forcedLookupWithoutNewEvidenceReviewsRefusalExactlyOnce() throws Exception {
        background(.57, .02);
        var steer = hooks.afterLlm(longCtx, refuses);
        assertEquals("assess", steer.getModel().getToolCalls(0).getName());
        hooks.tool("assess").execute(ctx, steer.getModel().getToolCalls(0));
        runLookup();
        assertEquals(task.evidenceVersion, task.lookupSteerVersion);
        var step2 = ctx.toBuilder().setStep(2).build();
        assertEquals(Action.CONTINUE, hooks.afterLlm(step2, refuses).getAction());
        assertEquals(Action.CONTINUE, hooks.afterLlm(step2, refuses).getAction());
        assertEquals(missing(), hooks.finish(step2, refuses.getContent()).getAnswer());
        assertEquals(EvidenceState.NO_EVIDENCE, task.evidenceState);
        assertNotNull(task.verifiedDraft);
        assertEquals(1, task.receipts.stream().filter(r -> r.stage().equals("ANSWER_VERIFY")).count());
        verify(jev, times(2)).evaluate(anyMap(), anyMap(), anyLong());
    }

    @Test void voluntaryLookupWithSameInputsConfirmsTheSameMiss() throws Exception {
        background(.57, .02);
        runLookup();
        assertEquals(Action.CONTINUE, hooks.afterLlm(ctx, refuses).getAction());
        assertEquals(missing(), hooks.finish(ctx, refuses.getContent()).getAnswer());
        assertEquals(EvidenceState.NO_EVIDENCE, task.evidenceState);
        verify(jev, times(2)).evaluate(anyMap(), anyMap(), anyLong());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"keyword, 12.6", "keyword, .80", "entity, .94"})
    void rawLexicalScoreDoesNotVetoAConfirmedMiss(String sourceType, double score) throws Exception {
        background(new Hit("chunk", "doc", "a", "Historical background", null, "Archive", "txt",
                List.of(), sourceType, score, List.of("chunk"), List.of("chunk")), .02);
        runLookup();
        hooks.afterLlm(ctx, refuses);
        assertEquals(missing(), hooks.finish(ctx, refuses.getContent()).getAnswer());
        assertEquals(EvidenceState.NO_EVIDENCE, task.evidenceState);
        verify(jev, times(2)).evaluate(anyMap(), anyMap(), anyLong());
    }

    @Test void exhaustedReviewBudgetNeverGrantsFallback() throws Exception {
        background(.57, .02);
        var steer = hooks.afterLlm(longCtx, refuses);
        hooks.tool("assess").execute(ctx, steer.getModel().getToolCalls(0));
        runLookup();
        task.jevBudget = task.jevCallsUsed;
        hooks.afterLlm(ctx, refuses);
        hooks.finish(ctx, refuses.getContent());
        assertEquals(EvidenceState.UNVERIFIED, task.evidenceState);
        verify(jev).evaluate(anyMap(), anyMap(), anyLong());
    }

    @Test void matchedEntityAloneRequiresAnotherIndependentLookup() throws Exception {
        background(.57, .4);
        runLookup();
        hooks.afterLlm(ctx, refuses);
        hooks.finish(ctx, refuses.getContent());
        assertEquals(EvidenceState.INSUFFICIENT, task.evidenceState);
    }

    @Test void twoFruitlessFollowUpsAndStrongNegativeReviewCanResolveWeakBackground() throws Exception {
        background(.57, .4);
        runLookup();
        hooks.tool("search").execute(ctx, search("other", "alternative wording"));
        hooks.context(ctx, question());
        assertEquals(3, task.searchRounds);
        hooks.afterLlm(ctx, refuses);
        hooks.finish(ctx, refuses.getContent());
        assertEquals(EvidenceState.NO_EVIDENCE, task.evidenceState);
    }

    @Test void strongVectorStillBlocksGeneralEvenAfterTwoFruitlessFollowUps() throws Exception {
        background(.32, .02);
        runLookup();
        hooks.tool("search").execute(ctx, search("other", "alternative wording"));
        hooks.context(ctx, question());
        hooks.afterLlm(ctx, refuses);
        var reply = hooks.finish(ctx, refuses.getContent());
        assertEquals(EvidenceState.INSUFFICIENT, task.evidenceState);
        assertEquals("The material found does not establish the requested facts.", reply.getAnswer());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({".05, false", ".35, false", ".05, true"})
    void verifiedRefusalWithAnUncitedAttachmentStaysInsufficient(double kbHasAnswer, boolean forced) throws Exception {
        var files = new ChatAttachmentService.Context("""
                [{"file":"notes.txt","content":"private background"}]
                """, List.of());
        task.turn = new AgentChat.Turn("task", "conv", "user", "latency", List.of("a"), files, turn().deadline());
        when(jev.canEvaluateAgent()).thenReturn(true);
        var scores = json.createObjectNode();
        for (String key : JevRouter.answerReviewQuestions().keySet())
            scores.putObject(key).put("type", "noul").put("noul", key.equals("kb_has_answer") ? kbHasAnswer : .05);
        when(jev.evaluate(anyMap(), anyMap(), anyLong())).thenReturn(scores);
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenReturn(Optional.of(List.of(hit("a", "Unrelated background"))));
        start();
        hooks.context(longCtx, question());
        hooks.tool("search").execute(ctx, search("manual", "kb lookup"));
        hooks.context(ctx, question());
        if (forced) {
            var steer = hooks.afterLlm(ctx, refuses).getModel().getToolCalls(0);
            assertEquals("assess", steer.getName());
            hooks.tool("assess").execute(ctx, steer);
        }
        runLookup();
        assertEquals(Action.CONTINUE, hooks.afterLlm(ctx, refuses).getAction());
        assertEquals(kbHasAnswer < .2 ? EvidenceState.NO_EVIDENCE : EvidenceState.INSUFFICIENT, task.verifiedState);
        var reply = hooks.finish(ctx, refuses.getContent());
        assertEquals(EvidenceState.INSUFFICIENT, task.evidenceState);
        assertEquals(GroundingService.notice(EvidenceState.INSUFFICIENT, "latency", ""), reply.getAnswer());
        assertTrue(task.sources.isEmpty());
        verify(jev, times(forced ? 2 : 1)).evaluate(argThat(state -> !state.containsKey("attachments")), anyMap(), anyLong());
        verify(jev, never()).canVerifyAnswer();
        assertEquals(unverified(), hooks.finish(ctx, "Unverified answer").getAnswer());
    }

    @Test void successfulEmptyLookupsWithFilesCanOnlyReturnAFixedRefusal() throws Exception {
        var files = new ChatAttachmentService.Context("""
                [{"file":"notes.txt","content":"private background"}]
                """, List.of());
        task.turn = new AgentChat.Turn("task", "conv", "user", "latency", List.of("a"), files, turn().deadline());
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenReturn(Optional.of(List.of()));
        start();
        hooks.context(longCtx, question());
        hooks.tool("search").execute(ctx, search("first", "latency"));
        hooks.context(ctx, question());
        assertEquals(unverified(), hooks.finish(ctx, refuses.getContent()).getAnswer());
        hooks.tool("search").execute(ctx, search("second", "response time"));
        hooks.context(ctx, question());
        assertEquals(2, task.searchRounds);
        assertEquals(Action.CONTINUE, hooks.afterLlm(ctx, refuses).getAction());
        assertEquals(GroundingService.notice(EvidenceState.INSUFFICIENT, "latency", ""),
                hooks.finish(ctx, refuses.getContent()).getAnswer());
        assertEquals(EvidenceState.INSUFFICIENT, task.evidenceState);
        assertTrue(task.sources.isEmpty());
        assertEquals(unverified(), hooks.finish(ctx, "Made up: 100 ms").getAnswer());
        task.retrievalFailed = true;
        assertEquals(unverified(), hooks.finish(ctx, refuses.getContent()).getAnswer());
        verify(jev, never()).evaluate(anyMap(), anyMap(), anyLong());
        verify(jev, never()).verifyAnswer(anyMap(), anyMap(), anyLong());
    }

    @Test void singleImageAliasIsVerifiedAgainstThatImageAlone() {
        var files = new ChatAttachmentService.Context("""
                [{"file":"notes.txt","content":"unrelated"},{"kind":"image","file":"graph.png","content":"12 ms"}]
                """, List.of());
        task.turn = new AgentChat.Turn("task", "conv", "user", "latency", List.of("a"), files, turn().deadline());
        start();
        hooks.context(longCtx, question());
        verifyNewDraft();
        String answer = "The attached image shows 12 ms.";
        assertEquals(Action.CONTINUE, hooks.afterLlm(ctx, ModelResult.newBuilder().setContent(answer).build()).getAction());
        assertEquals(answer, hooks.finish(ctx, answer).getAnswer());
        assertEquals(EvidenceState.GROUNDED, task.evidenceState);
        assertTrue(task.sources.isEmpty());
        verify(jev).verifyAnswer(argThat(state -> {
            String evidence = state.get("passages").toString();
            return evidence.contains("graph.png") && evidence.contains("attached image") && !evidence.contains("notes.txt");
        }), anyMap(), anyLong());
        verify(jev, never()).evaluate(anyMap(), anyMap(), anyLong());
    }

    @Test void namedAttachmentIsReviewedWithoutUnrelatedKnowledgeBasePassages() throws Exception {
        var files = new ChatAttachmentService.Context("""
                [{"file":"notes.txt","content":"latency target 12 ms","resource":"secret"},
                 {"file":"other.txt","content":"private data"}]
                """, List.of());
        task.turn = new AgentChat.Turn("task", "conv", "user", "latency", List.of("a"), files, turn().deadline());
        start();
        hooks.context(longCtx, question());
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenReturn(Optional.of(List.of(hit("a", "Unrelated context only"))));
        hooks.tool("search").execute(ctx, search("manual", "kb lookup"));
        hooks.context(ctx, question());
        assertEquals(1, task.selection.hits().size());
        verifyNewDraft();
        String answer = "根据附件 notes.txt，延迟目标为 12 毫秒。";
        var draft = ModelResult.newBuilder().setContent(answer).build();
        assertEquals(Action.CONTINUE, hooks.afterLlm(ctx, draft).getAction());
        assertEquals(answer, hooks.finish(ctx, answer).getAnswer());
        assertEquals(EvidenceState.GROUNDED, task.evidenceState);
        assertTrue(task.sources.isEmpty());
        verify(jev).verifyAnswer(argThat(state -> {
            String parts = state.get("passages").toString();
            return parts.contains("notes.txt") && !parts.contains("Unrelated") && !parts.contains("secret")
                    && !parts.contains("private data");
        }), anyMap(), anyLong());
        verify(jev, never()).evaluate(anyMap(), anyMap(), anyLong());
    }

    @Test void gapReceiptUsesActualStepAfterListingDocuments() throws Exception {
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenReturn(Optional.of(List.of()));
        start();
        hooks.context(longCtx, question());
        when(sources.listDocuments(any(), anyInt())).thenReturn("no documents");
        var call = Call.newBuilder().setName("list_documents").setArgumentsJson("{}").setId("listing").build();
        var docs = hooks.tool("list_documents").execute(longCtx, call).getToolResult();
        var history = question().toBuilder().addItems(ChatMessage.newBuilder().setRole(ChatMessage.Role.TOOL)
                .setName("list_documents").setContent(docs)).build();
        var step1 = longCtx.toBuilder().setStep(1).build();
        hooks.context(step1, history);
        var h = hooks.afterLlm(step1, refuses);
        assertEquals("gap-1", h.getModel().getToolCalls(0).getId());
        assertEquals(1, task.receipts.stream().filter(r -> r.stage().equals("GAP_LOOKUP")).findFirst().orElseThrow().step());
    }

    @Test void fourIndependentSearchesKeepAllFourSlotsEach() throws Exception {
        task.queries.add("original");
        task.failedChecks.add("coverage");
        var b = ModelResult.newBuilder();
        for (int i = 1; i <= 4; i++) b.addToolCalls(search("s" + i, "term " + i));
        var call = hooks.afterLlm(ctx, b.build()).getModel().getToolCalls(0);
        assertEquals("search_batch", call.getName());
        when(pipeline.searchFresh(anyList(), anyList(), any(), any(), anyInt(), anyBoolean(), anyList()))
                .thenAnswer(inv -> {
                    List<String> query = inv.getArgument(1);
                    return Optional.of(java.util.stream.IntStream.range(0, 6)
                            .mapToObj(i -> hit(query.get(0) + i, "evidence " + query.get(0) + i + " long".repeat(800))).toList());
                });
        String output = hooks.tool("search_batch").execute(ctx, call).getToolResult();
        assertTrue(output.contains("<context id=\"来源16\""));
        assertFalse(output.contains("<omitted"));
        assertEquals(16, task.selection.hits().size());
        assertEquals(1, task.searchRounds);
        assertEquals(0, task.jevCallsUsed);
    }

    @Test void correctedAnswerGetsSameTimeoutCapButStillFailsClosedOnError() {
        task.selection = Selection.unranked(List.of(hit("a", "latency 200 ms")));
        task.searchRounds = 2;
        hooks.context(longCtx, question());
        when(jev.canEvaluateAgent()).thenReturn(true);
        var scores = json.createObjectNode();
        for (String key : JevRouter.answerReviewQuestions().keySet())
            scores.putObject(key).put("type", "noul").put("noul", key.equals("kb_has_answer") ? .98 : .02);
        when(jev.evaluate(anyMap(), anyMap(), anyLong())).thenReturn(scores);
        when(jev.canVerifyAnswer()).thenReturn(true);
        when(jev.verifyAnswer(anyMap(), anyMap(), anyLong())).thenThrow(new IllegalStateException("timeout"));
        var first = hooks.afterLlm(longCtx, ModelResult.newBuilder().setContent("300 ms [来源1]").build());
        assertEquals(Action.MODIFY, first.getAction());
        assertEquals(1, task.verifySteers);
        var revised = ModelResult.newBuilder().setContent("200 ms [来源1]").build();
        assertEquals(Action.CONTINUE, hooks.afterLlm(ctx, revised).getAction());
        assertEquals(unverified(), hooks.finish(ctx, revised.getContent()).getAnswer());
        verify(jev).evaluate(anyMap(), anyMap(), eq(14000L));
        verify(jev).verifyAnswer(anyMap(), anyMap(), eq(14000L));
    }
}
