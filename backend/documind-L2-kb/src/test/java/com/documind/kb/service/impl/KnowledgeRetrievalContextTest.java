package com.documind.kb.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.documind.kb.dao.entity.KnowledgeChunkDO;
import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.kb.service.KnowledgeVectorSearchService.Hit;

import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

class KnowledgeRetrievalContextTest {

    private static KnowledgeChunkDO chunk(
            String id,
            int index,
            String content,
            String header,
            String preId,
            String nextId) {
        return KnowledgeChunkDO.builder()
                .id(id)
                .kbId("kb-1")
                .docId("doc-1")
                .chunkIndex(index)
                .content(content)
                .contextHeader(header)
                .chunkType("text")
                .parseVersion(1L)
                .preChunkId(preId)
                .nextChunkId(nextId)
                .build();
    }

    private static Hit hit(String id, String content) {
        return new Hit(
                id,
                "doc-1",
                "kb-1",
                content,
                0.1,
                "doc.md",
                "md",
                List.of(),
                "vector",
                0.9,
                List.of(id),
                List.of(id),
                null,
                null,
                null,
                null,
                1L);
    }

    @Test
    void adjacentNonOverlappingChunksInSameSectionMergeInDocumentOrder() {
        KnowledgeChunkMapper mapper = mock(KnowledgeChunkMapper.class);
        String body0 = "A".repeat(380);
        String body1 = "B".repeat(380);
        var c0 = chunk("c0", 0, body0, "## Section 1", null, "c1");
        var c1 = chunk("c1", 1, body1, "## Section 1", "c0", null);
        when(mapper.eligibleChunks(eq("col"), anyList(), any())).thenReturn(List.of(c1, c0));

        // c1 ranked higher than c0, should still merge in document order: c0 then c1
        var out =
                new KnowledgeRetrievalContext(mapper, OffsetDateTime.now(ZoneOffset.UTC))
                        .expand("col", List.of(hit("c1", body1), hit("c0", body0)));

        assertEquals(1, out.size());
        assertEquals(body0 + "\n\n" + body1, out.get(0).content());
        assertTrue(out.get(0).matchedChunkIds().containsAll(List.of("c0", "c1")));
    }

    @Test
    void adjacentChunksWithDifferentHeadersDoNotMerge() {
        KnowledgeChunkMapper mapper = mock(KnowledgeChunkMapper.class);
        String body0 = "A".repeat(380);
        String body1 = "B".repeat(380);
        var c0 = chunk("c0", 0, body0, "## Section 1", null, "c1");
        var c1 = chunk("c1", 1, body1, "## Section 2", "c0", null);
        when(mapper.eligibleChunks(eq("col"), anyList(), any())).thenReturn(List.of(c0, c1));

        var out =
                new KnowledgeRetrievalContext(mapper, OffsetDateTime.now(ZoneOffset.UTC))
                        .expand("col", List.of(hit("c0", body0), hit("c1", body1)));

        assertEquals(2, out.size());
    }

    @Test
    void adjacentChunksWithBlankHeadersDoNotMerge() {
        KnowledgeChunkMapper mapper = mock(KnowledgeChunkMapper.class);
        String body0 = "A".repeat(380);
        String body1 = "B".repeat(380);
        var c0 = chunk("c0", 0, body0, "", null, "c1");
        var c1 = chunk("c1", 1, body1, "", "c0", null);
        when(mapper.eligibleChunks(eq("col"), anyList(), any())).thenReturn(List.of(c0, c1));

        var out =
                new KnowledgeRetrievalContext(mapper, OffsetDateTime.now(ZoneOffset.UTC))
                        .expand("col", List.of(hit("c0", body0), hit("c1", body1)));

        assertEquals(2, out.size());
    }

    @Test
    void shortChunkExpandsWithNeighborsUpToBudget() {
        KnowledgeChunkMapper mapper = mock(KnowledgeChunkMapper.class);
        var c0 = chunk("c0", 0, "Email header To: MedThink", "## Mail", null, "c1");
        var c1 = chunk("c1", 1, "Failover sequence is EU -> US.", "## Mail", "c0", "c2");
        var c2 = chunk("c2", 2, "RTO is 15 minutes.", "## Mail", "c1", null);
        when(mapper.eligibleChunks(eq("col"), eq(List.of("c1")), any())).thenReturn(List.of(c1));
        when(mapper.eligibleChunks(eq("col"), eq(List.of("c0", "c2")), any()))
                .thenReturn(List.of(c0, c2));

        var out =
                new KnowledgeRetrievalContext(mapper, OffsetDateTime.now(ZoneOffset.UTC))
                        .expand("col", List.of(hit("c1", c1.getContent())));

        assertEquals(1, out.size());
        String merged = out.get(0).content();
        assertTrue(merged.contains("MedThink"));
        assertTrue(merged.contains("Failover sequence"));
        assertTrue(merged.contains("RTO is 15 minutes"));
    }

    @Test
    void shortChunkDoesNotExpandAcrossDifferentSectionHeaders() {
        KnowledgeChunkMapper mapper = mock(KnowledgeChunkMapper.class);
        var c0 = chunk("c0", 0, "Previous passage tail.", "## Passage 5457", null, "c1");
        var c1 = chunk("c1", 1, "Short target chunk.", "## Passage 5458", "c0", "c2");
        var c2 = chunk("c2", 2, "Next passage body.", "## Passage 5459", "c1", null);
        when(mapper.eligibleChunks(eq("col"), eq(List.of("c1")), any())).thenReturn(List.of(c1));
        when(mapper.eligibleChunks(eq("col"), eq(List.of("c0", "c2")), any()))
                .thenReturn(List.of(c0, c2));

        var out =
                new KnowledgeRetrievalContext(mapper, OffsetDateTime.now(ZoneOffset.UTC))
                        .expand("col", List.of(hit("c1", c1.getContent())));

        assertEquals(1, out.size());
        assertEquals("Short target chunk.", out.get(0).content());
    }

    @Test
    void joinAvoidsTripleNewlineWhenAdjacentChunksAlreadyHaveTrailingNewline() {
        assertEquals(
                "description:\nIssue summary:",
                KnowledgeRetrievalContext.join("description:\n", "Issue summary:"));
        assertEquals(
                "description:\n\nIssue summary:",
                KnowledgeRetrievalContext.join("description:\n\n", "Issue summary:"));
    }

    @Test
    void prefetchesNeighborsForTwoSeedsInOneRead() {
        var mapper = mock(KnowledgeChunkMapper.class);
        var a = chunk("a", 0, "Alpha", "## A", null, "a1");
        var b = chunk("b", 4, "Beta", "## B", null, "b1");
        var a1 = chunk("a1", 1, "First neighbor", "## A", "a", null);
        var b1 = chunk("b1", 5, "Second neighbor", "## B", "b", null);
        when(mapper.eligibleChunks(eq("col"), eq(List.of("a", "b")), any())).thenReturn(List.of(a, b));
        when(mapper.eligibleChunks(eq("col"), eq(List.of("a1", "b1")), any())).thenReturn(List.of(a1, b1));

        var result = new KnowledgeRetrievalContext(mapper, OffsetDateTime.now(ZoneOffset.UTC))
                .expand("col", List.of(hit("a", "Alpha"), hit("b", "Beta")));

        assertEquals(2, result.size());
        assertTrue(result.get(0).content().contains("First neighbor"));
        assertTrue(result.get(1).content().contains("Second neighbor"));
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.times(2)).eligibleChunks(eq("col"), anyList(), any());
    }
}
