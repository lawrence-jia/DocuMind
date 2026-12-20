package com.documind.rag.service;

import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.EvidenceSnapshot;
import com.documind.rag.prompt.RagCitation;
import com.documind.repository.rerank.JevDecisionClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JevQuickAnswerServiceTest {
    @Test
    void returnsOnlyHostPreparedSourceTextAfterJevSelectsCandidate() {
        var jev = mock(JevDecisionClient.class);
        var properties = new RagChatProperties();
        properties.setJevQuickAnswerEnabled(true);
        properties.setJevQuickAnswerMaxCandidates(2);
        when(jev.supportsChoice()).thenReturn(true);
        when(jev.choose(eq("Redis 的持久化方式？"), anyList()))
                .thenReturn(java.util.Optional.of(new JevDecisionClient.Choice("candidate_1", .94)));
        var service = new JevQuickAnswerService(jev, properties);
        var citation = new RagCitation(1, "kb", "doc", "chunk", "Redis 支持 RDB 和 AOF 两种持久化方式。", .1,
                "redis.md", "md");

        var result = service.select("Redis 的持久化方式？",
                new EvidenceSnapshot(List.of(new EvidenceSnapshot.Passage(null, citation, "")), false),
                true, false, false, false);

        assertTrue(result.selected());
        assertEquals(citation, result.citation());
        assertTrue(result.text().contains("Redis 支持 RDB 和 AOF"));
        assertTrue(result.text().contains("[来源1]"));
        verify(jev).choose(eq("Redis 的持久化方式？"), argThat(items -> items.size() == 1
                && items.get(0).title().equals("candidate_1")
                && items.get(0).content().contains("RDB")));
    }

    @Test
    void leavesComplexQuestionsOnTheNormalGenerationPath() {
        var jev = mock(JevDecisionClient.class);
        var properties = new RagChatProperties();
        properties.setJevQuickAnswerEnabled(true);
        var service = new JevQuickAnswerService(jev, properties);
        var citation = new RagCitation(1, "kb", "doc", "chunk", "A 和 B。", .1, "doc.md", "md");

        var result = service.select("对比 A 和 B 的差异？",
                new EvidenceSnapshot(List.of(new EvidenceSnapshot.Passage(null, citation, "")), false),
                true, false, false, false);

        assertFalse(result.attempted());
        assertEquals("COMPLEX_QUESTION", result.reason());
        verifyNoInteractions(jev);
    }

    @Test
    void doesNotUseJevWhenTheSnapshotWasTruncated() {
        var jev = mock(JevDecisionClient.class);
        var properties = new RagChatProperties();
        properties.setJevQuickAnswerEnabled(true);
        var service = new JevQuickAnswerService(jev, properties);

        var result = service.select("Redis 是什么？",
                new EvidenceSnapshot(List.of(), true), true, false, false, false);

        assertFalse(result.attempted());
        assertEquals("EVIDENCE_NOT_READY", result.reason());
        verifyNoInteractions(jev);
    }
}
