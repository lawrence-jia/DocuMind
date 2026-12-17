package com.documind.rag.retrieval;

import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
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
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

import static com.documind.rag.retrieval.RetrievalPipeline.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RetrievalPipelineTest {
    final RagRetrievalService retrieval = mock(RagRetrievalService.class);
    final QueryRewriteService rewrite = mock(QueryRewriteService.class);
    final JevDecisionClient judge = mock(JevDecisionClient.class);
    final ResourceLimiter limits = new ResourceLimiter(1, 1, 1, 1, 1, 50, false);
    final RagChatProperties properties = new RagChatProperties();
    final ChatClient client = mock(ChatClient.class);
    final RetrievalPipeline pipeline = new RetrievalPipeline(retrieval, mock(QueryTermNormalizer.class), rewrite,
            new RagPromptBuilder(properties, new ObjectMapper()), judge, limits, client, new AiModelProperties(), properties);
    final Plan plan = new Plan("topic", QueryRewriteService.QueryIntent.KB_SEARCH, List.of("topic"), false);
    final List<RagEvidence> evidence = List.of(new RagEvidence.Vector(new Hit("a", "d", "kb", "topic", .1, "Book", "txt")));
    final OffsetDateTime time = OffsetDateTime.parse("2026-01-01T00:00:00Z");
    final Options options = new Options(null, "draft", 2, time);
    final RetrievalDiagnostics diagnostics = RetrievalDiagnostics.online(false);

    RetrievalPipelineTest() {
        properties.setFeedbackKinds(List.of(Kind.question));
        when(judge.isEnabled()).thenReturn(true);
        when(judge.decide(eq(JevTaskType.EVIDENCE_SUFFICIENCY), anyString(), anyList())).thenReturn(false);
        when(retrieval.retrieveRouted(anyList(), any(), eq(properties.getFeedbackKinds()), eq("draft"),
                same(diagnostics), eq(time))).thenReturn(evidence);
    }

    @Test void supplementsAtMostOnceWithSameScopeTimeDraftAndBudget() {
        properties.setMaxSearchQuestions(1);
        when(rewrite.fillGaps(anyString(), anyList(), any(), any())).thenReturn(List.of("topic", "gap", "extra"));
        var next = List.of(new RagRetrievalService.Target("kb", List.of("gap"), 2));
        when(retrieval.retrieveRouted(eq(next), any(), eq(properties.getFeedbackKinds()), eq("draft"),
                same(diagnostics), eq(time), eq(evidence), eq("topic"))).thenReturn(evidence);
        var result = pipeline.search(plan, List.of("kb", "kb"), options, diagnostics, Control.replay());
        assertEquals(List.of("gap"), result.followUp());
        assertEquals(Quality.PARTIAL, result.quality());
        assertTrue(pipeline.citations(plan, result).isEmpty());
        properties.setGroundingMode(RagChatProperties.GroundingMode.HYBRID_LABELED);
        assertEquals("a", pipeline.citations(plan, result).get(0).chunkId());
        verify(rewrite, times(1)).fillGaps(anyString(), anyList(), any(), any());
        verify(judge, times(2)).decide(eq(JevTaskType.EVIDENCE_SUFFICIENCY), eq("topic"), anyList());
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
        assertEquals(1, pipeline.citations(fixed, result).size());
        verify(retrieval).retrieveRouted(eq(List.of(new RagRetrievalService.Target("kb", fixed.queries(), 2))),
                any(), eq(List.of(Kind.question)), eq("draft"), same(diagnostics), eq(time));
        verifyNoInteractions(judge, rewrite, client);
    }

    @Test void cancellationStopsBeforeFirstRecall() {
        var cancelled = new Control(() -> true, new AtomicReference<>());
        assertThrows(CancellationException.class, () -> pipeline.search(plan, List.of("kb"), options, diagnostics, cancelled));
        verifyNoInteractions(retrieval, judge, rewrite, client);
    }

    @Test void confidenceShortcutWorksWithTraceCaptureOff() {
        properties.setFastAgreement(.2);
        diagnostics.compare(evidence, evidence);
        assertEquals(Quality.SUFFICIENT, pipeline.search(plan, List.of("kb"), options, diagnostics, Control.replay()).quality());
        verify(judge, never()).decide(any(), anyString(), anyList());
    }
}
