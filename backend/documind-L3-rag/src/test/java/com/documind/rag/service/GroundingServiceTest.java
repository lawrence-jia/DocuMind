package com.documind.rag.service;

import com.documind.kb.service.FallbackPolicy;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.repository.rerank.JevDecisionClient;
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
        for (var state : List.of(GROUNDED, PARTIAL, UNVERIFIED)) {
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
            assertEquals("refusal", GroundingService.labelGeneral("answer " + ref, "refusal"));
        }
        assertEquals("refusal", GroundingService.labelGeneral(" ", "refusal"));
        assertEquals(GroundingService.GENERAL_NOTICE + "\n\nbody", GroundingService.labelGeneral("body", "refusal"));
        assertEquals(-1, GroundingService.citationCount("claim [来源9999999999999999]", 2));
        assertEquals(-1, GroundingService.citationCount("claim [来源1] [来源X]", 2));
    }

    @Test void partialNeedsARealSupportedClaimWithExplicitGapsAndGoodReferences() {
        var raw = new ObjectMapper().createObjectNode();
        for (var key : List.of("supported", "complete", "citations", "partial"))
            raw.putObject(key).put("type", "noul").put("noul", key.equals("complete") ? .1 : .95);
        when(judge.canEvaluateAgent()).thenReturn(true);
        when(judge.evaluate(anyMap(), anyMap(), anyLong())).thenReturn(raw);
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
        when(judge.evaluate(anyMap(), anyMap(), anyLong())).thenThrow(new IllegalStateException("timeout"));
        assertEquals(UNVERIFIED, review());
    }

    private EvidenceState review() {
        return GroundingService.verify(judge, "A and B?", "A [来源1], no evidence for B", List.of("A"), 2000);
    }
}
