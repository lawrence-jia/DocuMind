package com.documind.kb.service.impl;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class KnowledgeChunkGovernanceSqlTest {
    private static final String NAMESPACE = "com.documind.kb.dao.mapper.";
    private static final Configuration MAPPERS = new Configuration();
    private static final OffsetDateTime AS_OF = OffsetDateTime.parse("2026-12-02T10:00:00Z");

    @BeforeAll
    static void parseMappers() throws Exception {
        for (String name : List.of("KnowledgeChunkMapper", "RetrievalPatchMapper")) {
            String resource = "mapper/" + name + ".xml";
            try (var xml = KnowledgeChunkGovernanceSqlTest.class.getClassLoader().getResourceAsStream(resource)) {
                assertNotNull(xml, resource);
                new XMLMapperBuilder(xml, MAPPERS, resource, MAPPERS.getSqlFragments()).parse();
            }
        }
    }

    @Test void everyChunkEvidenceQueryUsesTheSameBoundHalfOpenWindow() {
        for (String statement : List.of("searchVectors", "searchVectorsExact", "searchKeywordsBm25",
                "searchKeywordByTermBm25", "searchKeywords", "searchKeywordByTerm", "searchEntities", "eligibleChunks")) {
            var query = bound("KnowledgeChunkMapper", statement);
            String sql = normalized(query);
            assertTrue(sql.contains("d.lifecycle_status='active'"), statement);
            assertTrue(sql.contains("(d.effective_from is null or d.effective_from <= ?)"), statement);
            assertTrue(sql.contains("(d.effective_to is null or d.effective_to > ?)"), statement);
            assertTrue(query.getParameterMappings().stream().map(ParameterMapping::getProperty)
                    .filter("asOf"::equals).count() >= 2, statement);
        }
    }

    @Test void indexCandidateCtesScanOnlyTheirIndexedTableBeforeGovernanceJoins() {
        assertSingleTableCandidate("searchVectors", "ann", "t_knowledge_vector");
        assertSingleTableCandidate("searchKeywordsBm25", "bm25_hits", "t_knowledge_chunk");
        assertSingleTableCandidate("searchKeywordByTermBm25", "bm25_hits", "t_knowledge_chunk");
    }

    @Test void feedbackRecallAndRevalidationBindTheRequestTime() {
        for (String statement : List.of("search", "searchIntervals", "validIds")) {
            var query = bound("RetrievalPatchMapper", statement);
            String sql = normalized(query);
            assertTrue(sql.contains("documind_current_retrieval_patch_at(?)"), statement);
            if (!statement.equals("validIds")) {
                assertTrue(sql.contains("documind_retrieval_patch_source_at(?)"), statement);
            }
            assertTrue(query.getParameterMappings().stream().map(ParameterMapping::getProperty)
                    .anyMatch("asOf"::equals), statement);
        }
    }

    private static void assertSingleTableCandidate(String statement, String cte, String table) {
        String sql = normalized(bound("KnowledgeChunkMapper", statement));
        var candidate = Pattern.compile("with " + cte + " as (?:materialized )?\\((.*?)\\)\\s+select ").matcher(sql);
        assertTrue(candidate.find(), statement);
        String inner = candidate.group(1);
        assertTrue(inner.contains("from " + table + " "), statement);
        assertEquals(1, Pattern.compile("\\bfrom\\b").matcher(inner).results().count(), statement);
        assertFalse(inner.contains(" join "), statement);
        assertFalse(inner.contains("t_knowledge_document"), statement);
        assertTrue(sql.substring(candidate.end()).contains("d.lifecycle_status='active'"), statement);
    }

    private static BoundSql bound(String mapper, String statement) {
        return MAPPERS.getMappedStatement(NAMESPACE + mapper + "." + statement).getBoundSql(Map.of(
                "asOf", AS_OF, "ids", List.of("chunk"), "names", List.of("entity"), "kinds", List.of("interval")));
    }

    private static String normalized(BoundSql query) {
        return query.getSql().replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
    }
}
