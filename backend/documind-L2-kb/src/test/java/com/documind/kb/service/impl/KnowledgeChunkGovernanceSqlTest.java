package com.documind.kb.service.impl;

import com.documind.kb.dao.mapper.KnowledgeChunkMapper.Bm25Row;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.executor.resultset.DefaultResultSetHandler;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.RowBounds;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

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
        for (String statement : List.of("searchVectors", "searchVectorsExactInWindow", "searchVectorsExact",
                "searchKeywordsBm25", "searchKeywordByTermBm25", "searchKeywords", "searchKeywordByTerm", "searchEntities",
                "eligibleChunks", "publishedVersions")) {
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

    @Test void candidateCtesAndVectorCountPrefilterServingWindow() {
        for (String statement : List.of("searchVectors", "searchKeywordsBm25", "searchKeywordByTermBm25")) {
            String sql = normalized(bound("KnowledgeChunkMapper", statement));
            var candidate = Pattern.compile("with (?:ann|bm25_hits) as (?:materialized )?\\((.*?)\\)(?:, qualified as \\(|\\s+select )").matcher(sql);
            assertTrue(candidate.find(), statement);
            String inner = candidate.group(1);
            assertTrue(inner.contains("serving_eligible=true") || inner.contains("serving_eligible = true"), statement);
            assertTrue(inner.contains("doc_effective_from_bound <= ?"), statement);
            assertTrue(inner.contains("doc_effective_to_bound > ?"), statement);
        }
        String countSql = normalized(bound("KnowledgeChunkMapper", "hasAtLeastCollectionVectors"));
        assertTrue(countSql.contains("serving_eligible=true"));
        assertTrue(countSql.contains("doc_effective_from_bound <= ?"));
        assertTrue(countSql.contains("doc_effective_to_bound > ?"));

        String dfSql = normalized(bound("KnowledgeChunkMapper", "countKeywordTermDocs"));
        assertTrue(dfSql.contains("c.serving_eligible = true"));
        assertTrue(dfSql.contains("c.deleted = 0 and c.enabled = 1 and c.chunk_type <> 'parent_text'"));
        assertTrue(dfSql.contains("limit 500"));
        assertFalse(dfSql.contains("t_knowledge_document"));
    }

    @Test void exactVectorWindowScoresBeforeReadingSourceAndKeepsAnUnprojectedFallback() {
        String sql = normalized(bound("KnowledgeChunkMapper", "searchVectorsExactInWindow"));
        int candidateStart = sql.indexOf("), candidates as (");
        assertTrue(candidateStart > 0);
        String window = sql.substring(0, candidateStart);
        assertTrue(window.startsWith("with window_vectors as materialized ( select v.id,v.embedding <=>"));
        assertTrue(window.contains("from t_knowledge_vector v where v.collection_name=?"));
        assertTrue(window.contains("v.serving_eligible=true"));
        assertTrue(window.contains("v.doc_effective_from_bound <= ?"));
        assertTrue(window.contains("v.doc_effective_to_bound > ?"));
        assertFalse(window.contains(" join "));

        String candidatesAndHits = sql.substring(candidateStart);
        assertTrue(candidatesAndHits.contains("from window_vectors order by distance,id limit least(1000, greatest(? * 4, 80))"));
        assertTrue(candidatesAndHits.contains("v.collection_name=kb.collection_name"));
        assertTrue(candidatesAndHits.contains("kb.vector_enabled=true and c.chunk_type<>'parent_text'"));
        assertTrue(candidatesAndHits.contains("gp.parse_version=c.parse_version"));
        assertTrue(candidatesAndHits.contains("v.metadata->>'doc_id'=d.id and v.content=c.content"));
        assertTrue(candidatesAndHits.endsWith("order by a.distance,a.id limit ?"));

        String fallback = normalized(bound("KnowledgeChunkMapper", "searchVectorsExact"));
        assertFalse(fallback.contains("serving_eligible"));
        assertFalse(fallback.contains("doc_effective_from_bound"));
        assertFalse(fallback.contains("doc_effective_to_bound"));
    }

    @Test void keywordFallbackFiltersTheEligibleSetBeforeLimiting() {
        for (String statement : List.of("searchKeywords", "searchKeywordByTerm")) {
            String sql = normalized(bound("KnowledgeChunkMapper", statement));
            String candidates = sql.substring(sql.indexOf("scored as"), sql.indexOf("limit"));
            assertTrue(candidates.contains("d.lifecycle_status='active'"), statement);
            assertTrue(candidates.contains("c.published=true and c.parse_version=d.published_parse_version"), statement);
            assertTrue(candidates.contains("gp.parse_version=c.parse_version"), statement);
            assertTrue(candidates.contains("d.effective_to > ?"), statement);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mapsWindowSaturationWithOrWithoutAnEligibleHit(boolean hasHit) throws Exception {
        var query = MAPPERS.getMappedStatement(NAMESPACE + "KnowledgeChunkMapper.searchKeywordsBm25");
        var handler = new DefaultResultSetHandler(null, query, null, null, query.getBoundSql(Map.of()), RowBounds.DEFAULT);
        var jdbc = mock(Statement.class);
        var rows = mock(ResultSet.class);
        var columns = mock(ResultSetMetaData.class);
        var names = List.of("id", "doc_id", "kb_id", "content", "doc_name", "file_type", "distance",
                "source_locators", "authority_tier", "version_label", "effective_from", "effective_to",
                "published_parse_version", "window_full");
        when(jdbc.getResultSet()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(columns);
        when(columns.getColumnCount()).thenReturn(names.size());
        for (int i = 0; i < names.size(); i++) when(columns.getColumnLabel(i + 1)).thenReturn(names.get(i));
        when(rows.next()).thenReturn(true, false);
        when(rows.getBoolean("window_full")).thenReturn(true);
        if (hasHit) {
            when(rows.getObject("id")).thenReturn("eligible");
            when(rows.getString("id")).thenReturn("eligible");
        } else {
            when(rows.wasNull()).thenReturn(true);
        }

        var mapped = handler.handleResultSets(jdbc);

        assertEquals(1, mapped.size());
        var window = assertInstanceOf(Bm25Row.class, mapped.get(0));
        assertTrue(window.isWindowFull());
        if (hasHit) assertEquals("eligible", window.getHit().id());
        else assertNull(window.getHit());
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
        var candidate = Pattern.compile("with " + cte + " as (?:materialized )?\\((.*?)\\)(?:, qualified as \\(|\\s+select )").matcher(sql);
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
                "asOf", AS_OF, "ids", List.of("chunk"), "names", List.of("entity"),
                "kinds", List.of("interval"), "terms", List.of("tax")));
    }

    private static String normalized(BoundSql query) {
        return query.getSql().replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
    }
}
