package com.documind.rag.retrieval;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.List;

class LocalDppRerankerTest {

    @Test
    void distinctCandidatesKeepExactOriginalOrder() {
        var items = List.of("apple orchard harvest", "quantum physics equation", "medieval castle");
        assertEquals(items, LocalDppReranker.rank(items, s -> s, 3));
    }

    @Test
    void nearDuplicateSecondItemIsDemotedBehindComplementaryEvidence() {
        var first = "PostgreSQL connection pool timeout occurs when max connections are exhausted";
        var nearDup = "PostgreSQL connection pool timeout happens when max connections are exhausted";
        var complementary = "Increase HikariCP maximumPoolSize and configure idleTimeout in application.yml";

        var ranked = LocalDppReranker.rank(List.of(first, nearDup, complementary), s -> s, 2);
        assertEquals(first, ranked.get(0));
        assertEquals(complementary, ranked.get(1));
        assertEquals(nearDup, ranked.get(2));
    }
}
