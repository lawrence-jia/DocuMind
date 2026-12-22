package com.documind.rag.retrieval;

import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.RetrievalPatchService;
import com.documind.repository.chat.ChatRequest;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.kb.service.RetrievalPatchService.Kind;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.service.QueryRewriteService;
import com.documind.rag.service.QueryTermNormalizer;
import com.documind.repository.chat.ChatClient;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.repository.rerank.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

import static com.documind.rag.retrieval.RetrievalPipeline.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RetrievalPipelineTest {
    final KnowledgeBaseCatalog catalog = mock(KnowledgeBaseCatalog.class);
    final KnowledgeVectorSearchService search = mock(KnowledgeVectorSearchService.class);
    final EmbeddingService embeddings = mock(EmbeddingService.class);
    final RetrievalPatchService patches = mock(RetrievalPatchService.class);
    final QueryRewriteService rewrite = mock(QueryRewriteService.class);
    final JevDecisionClient judge = mock(JevDecisionClient.class);
    final ResourceLimiter limits = new ResourceLimiter(1, 1, 1, 1, 1, 50, false);
    final RagChatProperties properties = new RagChatProperties();
    final ChatClient client = mock(ChatClient.class);
    final AiModelProperties models = new AiModelProperties();
    final RagRetrievalService retrieval = new RagRetrievalService(catalog, embeddings, search, properties,
            mock(ConfiguredReranker.class), Optional.of(judge), patches, Optional.empty());
    final ObjectMapper json = new ObjectMapper();
    final RagPromptBuilder prompts = new RagPromptBuilder(properties, json);
    final QueryTermNormalizer terms = mock(QueryTermNormalizer.class);
    final RetrievalPipeline pipeline = new RetrievalPipeline(retrieval, terms, rewrite,
            prompts, judge, limits, client, models, properties);
    final Plan plan = new Plan("topic", QueryRewriteService.QueryIntent.KB_SEARCH, List.of("topic"), false);
    final Hit first = hit("a", "topic");
    final Hit second = hit("b", "intermediate");
    final Hit answer = hit("c", "answer");
    final List<ChatRequest> calls = new ArrayList<>();

    private static Hit hit(String id, String body) {
        return new Hit(id, "d", "kb", body, .1, "Book", "txt");
    }
    final OffsetDateTime time = OffsetDateTime.parse("2026-01-01T00:00:00Z");
    final Options options = new Options(null, "draft", 2, time, null);
    final RetrievalDiagnostics diagnostics = new RetrievalDiagnostics();

    RetrievalPipelineTest() {
        properties.setFeedbackKinds(List.of(Kind.question));
        properties.setMultihopExpansionEnabled(false);
        properties.setQueryExpansionEnabled(false);
        when(terms.normalize(anyString())).thenAnswer(inv -> inv.getArgument(0));
        models.getChat().setDefaultModel("test");
        when(judge.isEnabled()).thenReturn(true);
        when(judge.decide(eq(JevTaskType.EVIDENCE_SUFFICIENCY), anyString(), anyList())).thenReturn(false);
        when(catalog.requireReady("kb")).thenReturn(new KnowledgeBaseCatalog.Scope("kb", "Book", "collection", "vector"));
        when(embeddings.embed(anyString(), eq("vector"))).thenReturn(List.of(1f));
        when(search.search(eq("collection"), any(), anyInt(), eq(time))).thenReturn(List.of(first));
        when(search.expand(eq("collection"), anyList(), eq(time))).thenAnswer(c -> c.getArgument(1));
        when(search.retainCurrent(eq("collection"), anyList(), eq(time))).thenAnswer(c -> c.getArgument(1));
    }

    @Test void finalPublicationRechecksVisibilityAtTheTimeOfDelivery() {
        when(judge.decide(eq(JevTaskType.EVIDENCE_SUFFICIENCY), anyString(), anyList())).thenReturn(true);
        var snapshot = pipeline.search(plan, List.of("kb"), options, diagnostics, Control.replay()).snapshot();
        assertFalse(snapshot.passages().isEmpty());
        when(search.retainCurrent(eq("collection"), anyList(), any())).thenAnswer(c -> c.getArgument(1));
        assertTrue(pipeline.sourcesCurrent(List.of("kb"), snapshot, Control.replay()));
        when(search.retainCurrent(eq("collection"), anyList(), any())).thenReturn(List.of());
        assertFalse(pipeline.sourcesCurrent(List.of("kb"), snapshot, Control.replay()));
    }

    private void actions(String... responses) {
        when(client.newCall(any())).thenAnswer(c -> {
            var response = responses[calls.size()];
            calls.add(c.getArgument(0));
            var call = mock(ChatClient.Call.class);
            doAnswer(execution -> {
                execution.<ChatClient.DeltaListener>getArgument(0).onDelta(response);
                return null;
            }).when(call).execute(any());
            return call;
        });
    }

    private Result run() {
        return pipeline.search(plan, List.of("kb", "kb"), options, diagnostics, Control.replay());
    }

    private Round lookup(String query, RagRetrievalService.Selection prior) {
        return pipeline.lookup(List.of("kb", "kb"), List.of(query), time, prompts.evidenceBuilder("topic", ""),
                prior, Map.of(), () -> false).orElseThrow();
    }

    @Test void externalLookupSharesQuickExpansionAndRenderedEvidenceWithoutStartingAnotherPlanner() {
        properties.setTopK(2);
        when(search.search(eq("collection"), any(), eq(30), eq(time))).thenReturn(List.of(second, answer));
        when(judge.decide(any(), anyString(), anyList())).thenAnswer(c ->
                c.<List<String>>getArgument(2).stream().anyMatch(s -> s.contains("answer")));
        var quick = run();
        assertEquals(List.of("QUICK", "EXPAND"), diagnostics.rounds().stream()
                .map(RetrievalDiagnostics.Round::action).toList());
        var external = lookup("topic", RagRetrievalService.Selection.unranked(List.of()));
        assertEquals(quick.snapshot(), external.snapshot());
        assertEquals(quick.quality(), external.quality());
        assertEquals(quick.snapshot().citations(), external.snapshot().citations());
        verifyNoInteractions(client, rewrite);
    }

    @Test void serializedRoundKeepsActualScoresAndBridgesAndNeverSendsStaleContextToTheRanker() throws Exception {
        properties.setTopK(2);
        when(search.search(eq("collection"), any(), eq(30), eq(time)))
                .thenReturn(List.of(first, second), List.of(first, answer, hit("d", "alternative")));
        when(judge.scoreWithContext(eq("topic"), anyList(), eq(List.of()))).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, .85), new ConfiguredReranker.Rank(1, .75)));
        when(judge.scoreWithContext(eq("topic\ngap"), anyList(), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, .8), new ConfiguredReranker.Rank(1, .6)));
        var start = lookup("topic", RagRetrievalService.Selection.unranked(List.of()));
        assertEquals(Quality.PARTIAL, start.quality());
        var prior = json.readValue(json.writeValueAsBytes(start.selection()), RagRetrievalService.Selection.class);
        assertEquals(start.selection(), prior);
        assertFalse(prior.bridges().isEmpty());
        when(search.retainCurrent(eq("collection"), anyList(), eq(time))).thenAnswer(c ->
                c.<List<Hit>>getArgument(1).stream().filter(h -> !h.chunkId().equals("b")).toList());
        var next = lookup("gap", prior);
        verify(judge).scoreWithContext("topic\ngap", List.of(
                new JevDecisionClient.Candidate("Book", "answer"),
                new JevDecisionClient.Candidate("Book", "alternative")), List.of(
                new JevDecisionClient.Evidence("Book", "topic", .85)));
        assertEquals(List.of("answer", "topic"), next.snapshot().citations().stream().map(c -> c.snippet()).toList());
        assertEquals(2, next.selection().scores().size());
        verifyNoInteractions(client, rewrite);
    }

    @Test void externalPlannerCannotExpandScopeOrOverrideCancellation() {
        var other = new RagEvidence.Vector(new Hit("a", "doc", "other", "hidden", .1, "Book", "txt"));
        var prior = RagRetrievalService.Selection.unranked(List.of(other));
        assertThrows(CancellationException.class, () -> pipeline.lookup(List.of("kb"), List.of("topic"), time,
                prompts.evidenceBuilder("topic", ""), prior, Map.of(), () -> true));
        verifyNoInteractions(catalog, terms);
        assertThrows(com.documind.foundation.exceptions.ClientException.class, () -> lookup("topic", prior));
        verifyNoInteractions(client, rewrite, judge, embeddings, search);
    }

    @Test void aDisabledJudgeStillAllowsOneLookupWithoutInventingAnAssessment() {
        when(judge.isEnabled()).thenReturn(false);
        var result = lookup("topic", RagRetrievalService.Selection.unranked(List.of()));
        assertEquals(Quality.UNCHECKED, result.quality());
        assertEquals("topic", result.snapshot().citations().get(0).snippet());
        verify(judge, never()).decide(any(), anyString(), anyList());
        verifyNoInteractions(client, rewrite);
    }

    @Test void plansThenReadsAndSearchesInOneScopeWithoutReembeddingOrRejudgingIdenticalEvidence() {
        properties.setMaxSearchQuestions(1);
        actions("""
                {"missing_aspects":["missing name"],"follow_up_queries":["topic","gap","extra"]}
                """, """
                {"action":"read","handles":["chunk://2","chunk://99","external-id"]}
                """, """
                {"action":"search","queries":["answer"],"keep_evidence_ids":["chunk://1"]}
                """);
        when(search.searchKeywords(eq("collection"), eq("gap"), anyInt(), eq(time))).thenReturn(List.of(second));
        when(search.searchKeywords(eq("collection"), eq("answer"), anyInt(), eq(time))).thenReturn(List.of(answer));
        when(judge.decide(any(), anyString(), anyList())).thenAnswer(c ->
                c.<List<String>>getArgument(2).stream().anyMatch(text -> text.contains("answer")));
        var result = run();
        assertEquals(List.of("gap", "answer"), result.followUp());
        assertEquals(Quality.SUFFICIENT, result.quality());
        assertEquals(List.of("answer", "topic"), result.snapshot().citations().stream().map(c -> c.snippet()).toList());
        assertEquals("SUFFICIENT", diagnostics.stopReason());
        assertEquals(List.of("QUICK", "EXPAND", "PLAN_SEARCH", "READ", "SEARCH"),
                diagnostics.rounds().stream().map(RetrievalDiagnostics.Round::action).toList());
        assertEquals(1, diagnostics.rounds().get(3).read().size());
        assertEquals(List.of("missing name"), diagnostics.rounds().get(2).missing());
        assertEquals("c", diagnostics.stages().get("followUp/selected").get(0).chunkId());
        assertEquals("c", pipeline.citations(result).get(0).chunkId());
        assertEquals(2, calls.get(2).messages().size());
        verify(catalog).requireReady("kb");
        verify(embeddings).embed("topic", "vector");
        verify(judge, times(3)).decide(eq(JevTaskType.EVIDENCE_SUFFICIENCY), eq("topic"), anyList());
        verify(patches).search("kb", "gap", List.of(Kind.question), "draft", 30, time);
        verify(patches).positions(eq("kb"), anyList());
    }

    @Test void followUpExcludesPriorEvidenceBeforeRerankingAndRetainsActualScores() {
        actions("{\"queries\":[\"gap\"]}", "{\"action\":\"finish\"}");
        when(search.search(eq("collection"), any(), eq(30), eq(time)))
                .thenReturn(List.of(first, second), List.of(first, second, answer, hit("d", "alternative")));
        when(judge.scoreWithContext(eq("topic"), anyList(), eq(List.of()))).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, .85), new ConfiguredReranker.Rank(1, .75)));
        when(judge.scoreWithContext(eq("topic\ngap"), anyList(), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, .8), new ConfiguredReranker.Rank(1, .6)));
        var result = run();
        verify(judge).scoreWithContext("topic\ngap", List.of(
                new JevDecisionClient.Candidate("Book", "answer"),
                new JevDecisionClient.Candidate("Book", "alternative")), List.of(
                new JevDecisionClient.Evidence("Book", "topic", .85),
                new JevDecisionClient.Evidence("Book", "intermediate", .75)));
        assertEquals(List.of("answer", "topic"), result.snapshot().citations().stream().map(c -> c.snippet()).toList());
    }

    @Test void staleEvidenceDoesNotBypassStrictGroundingOrLoopForever() {
        actions("{\"queries\":[\"gap\"]}", "{\"action\":\"search\",\"queries\":[\"new\"]}");
        var result = run();
        assertEquals("NO_PROGRESS", diagnostics.stopReason());
        assertEquals(Quality.PARTIAL, result.quality());
        assertTrue(pipeline.citations(result).isEmpty());
        properties.setGroundingMode(RagChatProperties.GroundingMode.HYBRID_LABELED);
        assertTrue(pipeline.citations(result).isEmpty());
        verify(judge).decide(any(), anyString(), anyList());
    }

    @Test void finishNeverAcceptsAnUnknownHandleOrOverridesTheJudge() {
        actions("{\"action\":\"finish\",\"selected_handles\":[\"foreign\",\"chunk://41\"]}");
        var result = run();
        assertEquals(Quality.PARTIAL, result.quality());
        assertEquals("AGENT_FINISH", diagnostics.stopReason());
        assertTrue(pipeline.citations(result).isEmpty());
    }

    @Test void stopWhenReadAttemptsToLeaveTheRun() {
        actions("{\"action\":\"read\",\"handles\":[\"external-id\",\"chunk://42\"]}");
        assertEquals(Quality.PARTIAL, run().quality());
        assertEquals("NO_NEW_HANDLES", diagnostics.stopReason());
        assertEquals(1, calls.size());
    }

    @Test void repeatedQueryOrMalformedPlanCannotTriggerExtraRecall() {
        actions("{\"action\":\"search\",\"queries\":[\"TOPIC\"]}", "not json");
        assertEquals(List.of(), run().followUp());
        assertEquals("NO_NEW_QUERIES", diagnostics.stopReason());
        var another = new RetrievalDiagnostics();
        pipeline.search(plan, List.of("kb"), options, another, Control.replay());
        assertEquals("INVALID_ACTION", another.stopReason());
    }

    @Test void cancellationDuringToolCallReleasesTheSlotAndStopsRecall() {
        var active = new AtomicReference<ChatClient.Call>();
        var stopped = new AtomicBoolean();
        var call = mock(ChatClient.Call.class);
        when(client.newCall(any())).thenReturn(call);
        doAnswer(c -> {
            assertSame(call, active.get());
            stopped.set(true);
            c.<ChatClient.DeltaListener>getArgument(0).onDelta("cancel");
            return null;
        }).when(call).execute(any());
        assertThrows(CancellationException.class, () -> pipeline.search(plan, List.of("kb"), options,
                diagnostics, new Control(stopped::get, active)));
        assertNull(active.get());
        assertEquals(0, limits.chat.pressure());
        verify(call).cancel();
        verify(embeddings).embed("topic", "vector");
    }

    @Test void stepBudgetAndToolSwitchBoundPlanning() {
        properties.setMinimalAgentMaxSteps(1);
        actions("{\"queries\":[\"gap\"]}", "{\"action\":\"read\",\"handles\":[\"chunk://1\"]}");
        run();
        assertEquals("STEP_LIMIT", diagnostics.stopReason());
        assertEquals(2, calls.size());
    }

    @Test void sufficientEvidenceReturnsWithoutExpandingOrPlanning() {
        when(judge.decide(any(), anyString(), anyList())).thenReturn(true);
        assertEquals(Quality.SUFFICIENT, run().quality());
        assertEquals(1, diagnostics.rounds().size());
        verify(search, never()).searchEntities(anyString(), anyString(), anyInt(), any());
        verifyNoInteractions(rewrite, client);
    }

    @Test void rechecksPublishedSourcesAfterJudgingBeforeSendingAnyCitation() {
        when(judge.decide(any(), anyString(), anyList())).thenReturn(true);
        when(search.retainCurrent(anyString(), anyList(), eq(time))).thenReturn(List.of(first), List.of());
        var result = run();
        assertEquals("SOURCE_CHANGED", diagnostics.stopReason());
        assertEquals(Quality.EMPTY, result.quality());
        assertTrue(diagnostics.stages().get("selected").isEmpty());
        assertTrue(pipeline.citations(result).isEmpty());
    }

    @Test void disabledToolsStillAllowOnePlannedSearch() {
        properties.setMinimalAgentEnabled(false);
        actions("{\"action\":\"search\",\"queries\":[\"gap\"]}");
        assertEquals(List.of("gap"), run().followUp());
        assertEquals("AGENT_DISABLED", diagnostics.stopReason());
        assertEquals(1, calls.size());
    }

    @Test void optionalChannelOutageRetainsPreviouslyValidatedEvidence() {
        actions("{\"queries\":[\"gap\"]}");
        when(embeddings.embed("gap", "vector")).thenThrow(new IllegalStateException("offline"));
        var result = run();
        assertEquals("RECALL_UNAVAILABLE", diagnostics.stopReason());
        assertEquals("topic", result.snapshot().citations().get(0).snippet());
        assertTrue(diagnostics.rounds().get(2).degraded());
    }

    @Test void failedDecisionDoesNotBypassStrictGrounding() {
        when(judge.decide(any(), anyString(), anyList())).thenThrow(new IllegalStateException("offline"));
        var result = run();
        assertEquals("JEV_UNAVAILABLE", diagnostics.stopReason());
        assertFalse(pipeline.usable(result));
        verifyNoInteractions(client);
    }

    @Test void newQueriesAreBatchedWithOneEmbeddingAndSearchRequest() {
        properties.setMinimalAgentEnabled(false);
        var batch = List.of("gap1", "gap2");
        when(embeddings.embedQueries(batch, "vector")).thenReturn(List.of(List.of(1f), List.of(2f)));
        when(search.searchBatch(eq("collection"), anyList(), eq(30), eq(time)))
                .thenReturn(List.of(List.of(first), List.of(second)));
        actions("{\"queries\":[\"gap1\",\"gap2\",\"GAP1\"]}");
        assertEquals(batch, run().followUp());
        verify(embeddings).embedQueries(batch, "vector");
        verify(search).searchBatch(eq("collection"), anyList(), eq(30), eq(time));
        assertEquals(List.of("followUp/fused"), diagnostics.rounds().get(2).stages().stream()
                .filter(k -> k.endsWith("fused")).toList());
    }

    @Test void skipsOptionalWorkWhenResourcesAreSaturated() {
        var result = limits.chat.call(() -> pipeline.search(plan, List.of("kb"), options, diagnostics, Control.replay()));
        assertEquals(Quality.PARTIAL, result.quality());
        assertTrue(result.followUp().isEmpty());
        verifyNoInteractions(rewrite, client);
    }

    @Test void explicitReplayKeepsQueriesAndNeverGeneratesExtraTerms() {
        var fixed = Plan.fixed("topic", List.of("controlled"));
        var result = pipeline.search(fixed, List.of("kb"), options, diagnostics, Control.replay());
        assertEquals(Quality.UNCHECKED, result.quality());
        assertEquals(1, pipeline.citations(result).size());
        verify(patches).search("kb", "controlled", List.of(Kind.question), "draft", 30, time);
        assertEquals("FIXED_QUERIES", diagnostics.stopReason());
        verifyNoInteractions(judge, rewrite, client);
    }

    @Test void cancellationStopsBeforeFirstRecall() {
        var cancelled = new Control(() -> true, new AtomicReference<>());
        assertThrows(CancellationException.class, () -> pipeline.search(plan, List.of("kb"), options, diagnostics, cancelled));
        verifyNoInteractions(catalog, embeddings, judge, rewrite, client);
    }

    @Test void confidenceShortcutWorksWithTraceCaptureOff() {
        properties.setFastAgreement(.2);
        var diagnostics = RetrievalDiagnostics.online(false);
        when(search.searchKeywords(eq("collection"), eq("topic"), anyInt(), eq(time))).thenReturn(List.of(first));
        assertEquals(Quality.SUFFICIENT, pipeline.search(plan, List.of("kb"), options, diagnostics, Control.replay()).quality());
        verify(judge, never()).decide(any(), anyString(), anyList());
    }

    @Test void assessmentAgentAndAnswerShareTheSameRenderedBytesEvenWithAttachments() throws Exception {
        properties.setMaxInputBytes(12_000);
        properties.setGroundingMode(RagChatProperties.GroundingMode.HYBRID_LABELED);
        var attachment = "attachment".repeat(400);
        var longHit = hit("a", "topic <tag> & context. " + "a".repeat(16_000));
        when(search.search(eq("collection"), any(), anyInt(), eq(time))).thenReturn(List.of(longHit));
        actions("""
                {"action":"finish"}
                """);
        var result = pipeline.search(plan, List.of("kb"), new Options(null, "draft", 2, time, attachment),
                diagnostics, Control.replay());
        var snapshot = result.snapshot();
        assertTrue(snapshot.truncated());
        var context = snapshot.contexts().get(0);
        assertTrue(context.length() > 1800);
        assertTrue(context.contains("&lt;tag&gt; &amp;"));
        verify(judge).decide(JevTaskType.EVIDENCE_SUFFICIENCY, "topic", List.of(context));
        var agent = json.readTree(calls.get(0).messages().get(1).content());
        assertEquals(context, agent.at("/evidence/0/content").asText());
        var prepared = prompts.build("topic", snapshot, "摘要".repeat(900), List.of(), attachment);
        var user = prepared.messages().get(1).content();
        assertTrue(user.contains("<contexts>\n" + context + "</contexts>"));
        assertTrue(user.endsWith(attachment));
        assertEquals(snapshot.citations(), prepared.citations());
        assertTrue(pipeline.citations(result).isEmpty());
        assertEquals(snapshot.id(), diagnostics.rounds().get(0).snapshotId());
        assertEquals("CACHED", diagnostics.rounds().get(1).assessment());
        assertTrue(prepared.messages().stream().mapToInt(m ->
                m.content().getBytes(java.nio.charset.StandardCharsets.UTF_8).length).sum() <= properties.getMaxInputBytes());
    }

    @Test void statisticalPassCannotUseAQuestionTermOutsideTheSnapshot() {
        properties.setFastAgreement(0);
        properties.setMaxContextChars(6);
        when(search.search(eq("collection"), any(), anyInt(), eq(time))).thenReturn(List.of(hit("a", "prefix topic")));
        when(judge.decide(any(), anyString(), anyList())).thenReturn(true);
        var result = run();
        assertEquals("prefix", result.snapshot().citations().get(0).snippet());
        assertEquals("JEV", diagnostics.rounds().get(0).assessment());
        verify(judge).decide(JevTaskType.EVIDENCE_SUFFICIENCY, "topic", result.snapshot().contexts());
    }

    @Test void readCanPromoteExactTextAndReassessesEvenIfTheSourceIdIsUnchanged() throws Exception {
        properties.setMaxContextChars(24);
        var full = "topic " + "x".repeat(80) + " EU standby, max 4h";
        when(search.search(eq("collection"), any(), anyInt(), eq(time))).thenReturn(List.of(hit("a", full)));
        actions("""
                {"action":"read","handles":["chunk://1"]}
                """, """
                {"action":"finish","quotes":{"chunk://1":"EU standby, max 4h","foreign":"invented"}}
                """);
        when(judge.decide(any(), anyString(), anyList())).thenAnswer(c ->
                c.<List<String>>getArgument(2).get(0).contains("max 4h"));
        var result = run();
        var agent = json.readTree(calls.get(1).messages().get(1).content());
        assertFalse(agent.at("/evidence/0/content").asText().contains("max 4h"));
        assertEquals(full, agent.at("/read/0/content").asText());
        assertEquals(Quality.SUFFICIENT, result.quality());
        assertEquals("EU standby, max 4h", pipeline.citations(result).get(0).snippet());
        var rounds = diagnostics.rounds();
        assertNotEquals(rounds.get(0).snapshotId(), rounds.get(rounds.size() - 1).snapshotId());
        assertEquals(result.snapshot().id(), rounds.get(rounds.size() - 1).snapshotId());
        verify(judge, times(2)).decide(eq(JevTaskType.EVIDENCE_SUFFICIENCY), eq("topic"), anyList());
    }

    @Test void quoteSurvivesFollowUpAndCannotBeSuppliedByAnUnopenedSource() {
        var full = "topic " + "x".repeat(80) + " EU standby";
        properties.setMaxContextChars(24);
        when(search.search(eq("collection"), any(), anyInt(), eq(time))).thenReturn(List.of(hit("a", full)));
        when(search.searchKeywords(eq("collection"), eq("gap"), anyInt(), eq(time))).thenReturn(List.of(answer));
        actions("""
                {"action":"read","handles":["chunk://1"]}
                """, """
                {"action":"search","queries":["gap"],"quotes":{"chunk://1":"EU standby"}}
                """, """
                {"action":"finish","quotes":{"chunk://2":"ans","chunk://1":"forged"}}
                """);
        var result = run();
        assertEquals(List.of("EU standby", "answer"),
                result.snapshot().citations().stream().map(c -> c.snippet()).toList());
        assertEquals(result.snapshot().id(), diagnostics.rounds().get(3).snapshotId());
        verify(judge).decide(JevTaskType.EVIDENCE_SUFFICIENCY, "topic", result.snapshot().contexts());
    }

    @Test void noToolCanInventAnExcerptEvenOnAValidReadHandle() {
        actions("""
                {"action":"read","handles":["chunk://1"]}
                """, """
                {"action":"finish","quotes":{"chunk://1":"forged"}}
                """);
        var result = run();
        assertEquals("topic", result.snapshot().citations().get(0).snippet());
        verify(judge).decide(any(), anyString(), anyList());
    }

    @Test void standardSearchJudgesTheSameSnapshotWhenFollowUpIsDisabled() {
        properties.setFollowUpEnabled(false);
        properties.setMaxContextChars(3);
        when(judge.decide(any(), anyString(), anyList())).thenReturn(true);
        var result = run();
        assertEquals("top", pipeline.citations(result).get(0).snippet());
        assertEquals(result.snapshot().id(), diagnostics.rounds().get(0).snapshotId());
        verify(judge).decide(JevTaskType.EVIDENCE_SUFFICIENCY, "topic", result.snapshot().contexts());
        verifyNoInteractions(client);
    }

    @Test void standardSearchAlsoRejectsSourcesWithdrawnDuringAssessment() {
        properties.setFollowUpEnabled(false);
        when(judge.decide(any(), anyString(), anyList())).thenReturn(true);
        when(search.retainCurrent(anyString(), anyList(), eq(time))).thenReturn(List.of(first), List.of());
        var result = run();
        assertEquals(Quality.EMPTY, result.quality());
        assertEquals("SOURCE_CHANGED", diagnostics.stopReason());
        assertTrue(pipeline.citations(result).isEmpty());
        assertNotEquals(diagnostics.rounds().get(0).snapshotId(), result.snapshot().id());
    }

    @Test void unavailableJudgeAfterReadCannotAuthoriseAChangedSnapshotInStrictMode() {
        actions("""
                {"action":"read","handles":["chunk://1"]}
                """, """
                {"action":"finish","quotes":{"chunk://1":"top"}}
                """);
        when(judge.decide(any(), anyString(), anyList())).thenReturn(false).thenThrow(new IllegalStateException("offline"));
        var result = run();
        assertEquals("JEV_UNAVAILABLE", diagnostics.stopReason());
        assertEquals(Quality.PARTIAL, result.quality());
        assertTrue(pipeline.citations(result).isEmpty());
    }
}
