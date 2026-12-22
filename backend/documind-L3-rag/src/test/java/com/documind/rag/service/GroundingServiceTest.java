package com.documind.rag.service;

import com.documind.kb.service.FallbackPolicy;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.repository.rerank.JevDecisionClient;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.rag.prompt.EvidenceSnapshot;
import com.documind.rag.retrieval.RagEvidence;
import com.documind.rag.retrieval.RetrievalDiagnostics;
import com.documind.rag.retrieval.RetrievalPipeline;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.documind.rag.service.EvidenceState.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GroundingServiceTest {
    private final KnowledgeBaseCatalog catalog = mock(KnowledgeBaseCatalog.class);
    private final JevDecisionClient judge = mock(JevDecisionClient.class);
    private final GroundingService service = new GroundingService(catalog, judge);

    @Test void generalRequiresEveryReadyLibraryAndOnlyAConfirmedMiss() {
        when(catalog.requireReady("open")).thenReturn(new KnowledgeBaseCatalog.Scope(
                "open", "open", "col", "m", true, true, FallbackPolicy.GENERAL_FALLBACK));
        when(catalog.requireReady("strict")).thenReturn(new KnowledgeBaseCatalog.Scope("strict", "strict", "col", "m"));
        assertFalse(service.allowsGeneral(List.of(), NO_EVIDENCE, false));
        assertFalse(service.allowsGeneral(List.of("open"), NO_EVIDENCE, true));
        for (var state : List.of(GROUNDED, PARTIAL, INSUFFICIENT, UNVERIFIED)) {
            assertFalse(service.allowsGeneral(List.of("open"), state, false));
        }
        verifyNoInteractions(catalog);
        assertTrue(service.allowsGeneral(List.of("open", "open"), NO_EVIDENCE, false));
        assertFalse(service.allowsGeneral(List.of("open", "strict"), NO_EVIDENCE, false));
        assertFalse(service.allowsGeneral(List.of("strict", "open"), NO_EVIDENCE, false));
        assertFalse(service.allowsGeneral(List.of("open", "unknown"), NO_EVIDENCE, false));
        assertEquals(FallbackPolicy.STRICT_ABSTAIN, FallbackPolicy.parse(null));
        assertThrows(com.documind.foundation.exceptions.ClientException.class, () -> FallbackPolicy.parse("OPEN"));
    }

    @Test void anyCitationOnTheGeneralChannelDiscardsTheWholeDraft() {
        for (String ref : List.of("[来源1]", "【来源2】", "[source 2]", "[2]", "[来源X]", "[来源", "<context id='来源1'>")) {
            assertEquals("refusal", GroundingService.labelGeneral("answer " + ref, "refusal", "问题"));
        }
        assertEquals("refusal", GroundingService.labelGeneral(" ", "refusal", "问题"));
        assertEquals(GroundingService.GENERAL_NOTICE + "\n\nbody", GroundingService.labelGeneral("body", "refusal", "问题"));
        assertEquals(-1, GroundingService.citationCount("claim [来源9999999999999999]", 2));
        assertEquals(-1, GroundingService.citationCount("claim [来源1] [来源X]", 2));
    }

    @Test void partialNeedsARealSupportedClaimWithExplicitGapsAndGoodReferences() {
        var raw = new ObjectMapper().createObjectNode();
        for (var key : List.of("supported", "complete", "citations", "partial"))
            raw.putObject(key).put("type", "noul").put("noul", key.equals("complete") ? .1 : .95);
        when(judge.canVerifyAnswer()).thenReturn(true);
        when(judge.verifyAnswer(anyMap(), anyMap(), anyLong())).thenReturn(raw);
        assertEquals(PARTIAL, review());
        raw.withObject("/partial").put("noul", .1);
        assertEquals(UNVERIFIED, review());
        raw.withObject("/complete").put("noul", .94);
        assertEquals(GROUNDED, review());
        raw.withObject("/citations").put("noul", .1);
        assertEquals(UNVERIFIED, review());
        raw.withObject("/citations").put("noul", .99);
        raw.withObject("/supported").put("noul", "0.99");
        assertEquals(UNVERIFIED, review());
        when(judge.verifyAnswer(anyMap(), anyMap(), anyLong())).thenThrow(new IllegalStateException("timeout"));
        assertEquals(UNVERIFIED, review());
    }

    private EvidenceState review() {
        return GroundingService.verify(judge, "A and B?", "A [来源1], no evidence for B", List.of("A"), 2000);
    }


    @Test void codeYearsAndHeadingsAreNotReferences() {
        for (String text : List.of("arr[0]", "lst[1]", "value [2024]", "【1】 说明", "arr[0][1]",
                "`array[0]`", "```java\nint[] i = {1};\ni[0] = 0;\n```")) {
            assertTrue(GroundingService.labelGeneral(text, "refused", "Example?").endsWith(text), text);
            assertEquals(0, GroundingService.citationCount(text, 1), text);
            assertEquals(1, GroundingService.citationCount(text + " [来源1]", 1), text);
        }
        assertEquals(2, GroundingService.citationCount("claim [1][2]", 2));
        assertEquals(-1, GroundingService.citationCount("claim [来源2024]", 1));
        assertEquals(-1, GroundingService.citationCount("claim [72]", 1));
        assertEquals("refused", GroundingService.labelGeneral("arr[0] [来源1]", "refused", "问题"));
        assertTrue(GroundingService.labelGeneral("answer", "refused", "What is it?").contains("general knowledge"));
    }

    @Test void unsupportedTextIsNotAnAttachmentAndARefusalDoesNotGrantFallback() {
        var snap = com.documind.rag.prompt.EvidenceSnapshot.EMPTY;
        assertEquals(INSUFFICIENT, service.review("who?", "no relevant evidence", snap, "", 16000));
        assertEquals(UNVERIFIED, service.review("who?", "附件 f.txt 说是张三。", snap, "not json", 16000));
        assertEquals(UNVERIFIED, service.review("who?", "见 f.txt", snap,
                "[{\"file\":\"other.txt\",\"content\":\"张三\"}]", 16000));
        verifyNoInteractions(judge);
    }

    @Test void onlyStrongIndependentChecksAcceptMarginalCompleteness() {
        var raw = new ObjectMapper().createObjectNode();
        for (var key : List.of("supported", "complete", "citations", "partial"))
            raw.putObject(key).put("type", "noul").put("noul", key.equals("complete") ? .50 : key.equals("partial") ? .10 : .65);
        when(judge.verifyAnswer(anyMap(), anyMap(), anyLong())).thenReturn(raw);
        assertEquals(UNVERIFIED, review());
        raw.withObject("/supported").put("noul", .75);
        raw.withObject("/citations").put("noul", .75);
        assertEquals(PARTIAL, review());
        raw.withObject("/complete").put("noul", .55);
        assertEquals(GROUNDED, review());
        raw.withObject("/citations").put("noul", .55);
        assertEquals(UNVERIFIED, review());
        raw.withObject("/citations").put("noul", .65);
        assertEquals(GROUNDED, review());
    }

    @Test void missingLibraryWithRealCatalogDeniesGeneralGeneration() {
        var bases = mock(com.documind.kb.dao.mapper.KnowledgeBaseMapper.class);
        var actual = new com.documind.kb.service.impl.DefaultKnowledgeBaseCatalog(bases, null);
        assertFalse(new GroundingService(actual, judge).allowsGeneral(List.of("x"), NO_EVIDENCE, false));
    }

    private RetrievalPipeline.Result background(double distance, boolean truncated) {
        var hit = new KnowledgeVectorSearchService.Hit("c", "doc", "kb", "overview", distance, "manual", "txt");
        var passage = new EvidenceSnapshot.Passage(new RagEvidence.Vector(hit), null, "overview");
        var snapshot = new EvidenceSnapshot(List.of(passage), truncated);
        return new RetrievalPipeline.Result(snapshot, RetrievalPipeline.Quality.PARTIAL, List.of("alternative"));
    }

    private RetrievalDiagnostics completedSearch(boolean degraded) {
        var diagnostic = mock(RetrievalDiagnostics.class);
        var first = mock(RetrievalDiagnostics.Round.class);
        var next = mock(RetrievalDiagnostics.Round.class);
        when(first.queries()).thenReturn(List.of("original"));
        when(next.queries()).thenReturn(List.of("alternative"));
        when(next.degraded()).thenReturn(degraded);
        when(diagnostic.rounds()).thenReturn(List.of(first, next));
        when(diagnostic.stopReason()).thenReturn("NO_PROGRESS");
        return diagnostic;
    }

    @Test void quickBackgroundRequiresIndependentHighConfidenceAbsenceAndNoPartialSupport() {
        var diagnostic = completedSearch(false);
        var raw = new ObjectMapper().createObjectNode();
        raw.putObject("any_support").put("type", "noul").put("noul", .05);
        raw.putObject("background_only").put("type", "noul").put("noul", .98);
        when(judge.canVerifyAnswer()).thenReturn(true);
        when(judge.verifyAnswer(anyMap(), anyMap(), anyLong())).thenReturn(raw);
        var result = background(.60, false);
        assertEquals(NO_EVIDENCE, service.reviewMiss("when?", result, diagnostic, 5000));
        verify(judge).verifyAnswer(argThat(state -> !state.containsKey("answer")
                && state.get("passages").equals(List.of("overview"))), anyMap(), eq(5000L));
        raw.withObject("/any_support").put("noul", .30);
        assertEquals(INSUFFICIENT, service.reviewMiss("when?", result, diagnostic, 5000));
        raw.remove("any_support");
        assertEquals(UNVERIFIED, service.reviewMiss("when?", result, diagnostic, 5000));
    }

    @Test void strongIncompleteOrDegradedSearchNeverSpendsAMissCheck() {
        var diagnostic = completedSearch(false);
        var result = background(.65, false);
        assertEquals(INSUFFICIENT, service.reviewMiss("who?", background(.31, false), diagnostic, 8000));
        assertEquals(UNVERIFIED, service.reviewMiss("who?", background(.65, true), diagnostic, 8000));
        assertEquals(UNVERIFIED, service.reviewMiss("who?", result, completedSearch(true), 8000));
        when(diagnostic.stopReason()).thenReturn("LOAD_LIMIT");
        assertEquals(INSUFFICIENT, service.reviewMiss("who?", result, diagnostic, 8000));
        verifyNoInteractions(judge);
    }
}
