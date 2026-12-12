package com.documind.kb.service.impl;

import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.kb.dao.mapper.KnowledgeChunkMapper.Bm25Row;
import com.documind.kb.dao.mapper.RetrievalPatchMapper;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockDataProvider;
import org.jooq.tools.jdbc.MockExecuteContext;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class KnowledgeChunkGovernanceSqlTest {
    private static final OffsetDateTime AS_OF = OffsetDateTime.parse("2026-12-02T10:00:00Z");

    private record RecordedSql(String sql, Object[] bindings) {}

    private static final class SqlRecorder {
        final List<RecordedSql> queries = new ArrayList<>();
        final AtomicBoolean returnWindowRow = new AtomicBoolean(false);
        final AtomicBoolean windowHasHit = new AtomicBoolean(false);
        final DSLContext dsl;
        final KnowledgeChunkMapper chunks;
        final RetrievalPatchMapper patches;

        SqlRecorder() {
            MockDataProvider provider = (MockExecuteContext ctx) -> {
                queries.add(new RecordedSql(ctx.sql(), ctx.bindings()));
                if (returnWindowRow.get()) {
                    var fId = DSL.field("id", String.class);
                    var fDocId = DSL.field("doc_id", String.class);
                    var fKbId = DSL.field("kb_id", String.class);
                    var fContent = DSL.field("content", String.class);
                    var fDocName = DSL.field("doc_name", String.class);
                    var fFileType = DSL.field("file_type", String.class);
                    var fDistance = DSL.field("distance", Double.class);
                    var fLocators = DSL.field("source_locators", String.class);
                    var fTier = DSL.field("authority_tier", Integer.class);
                    var fVersionLabel = DSL.field("version_label", String.class);
                    var fEffFrom = DSL.field("effective_from", OffsetDateTime.class);
                    var fEffTo = DSL.field("effective_to", OffsetDateTime.class);
                    var fPubVer = DSL.field("published_parse_version", Long.class);
                    var fWindowFull = DSL.field("window_full", Boolean.class);
                    var r = DSL.using(SQLDialect.POSTGRES).newResult(
                            fId, fDocId, fKbId, fContent, fDocName, fFileType, fDistance,
                            fLocators, fTier, fVersionLabel, fEffFrom, fEffTo, fPubVer, fWindowFull);
                    r.add(DSL.using(SQLDialect.POSTGRES).newRecord(
                                    fId, fDocId, fKbId, fContent, fDocName, fFileType, fDistance,
                                    fLocators, fTier, fVersionLabel, fEffFrom, fEffTo, fPubVer, fWindowFull)
                            .values(windowHasHit.get() ? "eligible" : null, null, null, null, null, null,
                                    0.5d, null, null, null, null, null, null, true));
                    return new MockResult[] {new MockResult(1, r)};
                }
                return new MockResult[] {new MockResult(0, DSL.using(SQLDialect.POSTGRES).newResult())};
            };
            this.dsl = DSL.using(new MockConnection(provider), SQLDialect.POSTGRES);
            this.chunks = new KnowledgeChunkMapper(dsl);
            this.patches = new RetrievalPatchMapper(dsl);
        }

        RecordedSql capture(Runnable call) {
            queries.clear();
            call.run();
            assertFalse(queries.isEmpty());
            return queries.get(queries.size() - 1);
        }
    }

    private static String normalized(RecordedSql query) {
        return query.sql().replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
    }

    private static long asOfBindingCount(RecordedSql query) {
        if (query.bindings() == null) return 0L;
        return Arrays.stream(query.bindings())
                .filter(b -> AS_OF.equals(b) || (b != null && b.toString().contains("2026-12-02")))
                .count();
    }

    @Test
    void everyChunkEvidenceQueryUsesTheSameBoundHalfOpenWindow() {
        var rec = new SqlRecorder();
        var calls = List.<MapEntry>of(
                new MapEntry("searchVectors", () -> rec.chunks.searchVectors("col", "[1,0]", 10, AS_OF)),
                new MapEntry("searchVectorsExactInWindow", () -> rec.chunks.searchVectorsExactInWindow("col", "[1,0]", 10, AS_OF)),
                new MapEntry("searchVectorsExact", () -> rec.chunks.searchVectorsExact("col", "[1,0]", 10, AS_OF)),
                new MapEntry("searchKeywordsBm25", () -> rec.chunks.searchKeywordsBm25("kb", "col", "q", 10, 80, AS_OF)),
                new MapEntry("searchKeywordByTermBm25", () -> rec.chunks.searchKeywordByTermBm25("col", "q", "tax", List.of("c1"), 10, 80, AS_OF)),
                new MapEntry("searchKeywords", () -> rec.chunks.searchKeywords("col", "q", 10, AS_OF)),
                new MapEntry("searchKeywordByTerm", () -> rec.chunks.searchKeywordByTerm("col", "q", "tax", List.of("c1"), 10, AS_OF)),
                new MapEntry("searchEntities", () -> rec.chunks.searchEntities("col", List.of("entity"), 10, AS_OF)),
                new MapEntry("eligibleChunks", () -> rec.chunks.eligibleChunks("col", List.of("chunk"), AS_OF)),
                new MapEntry("publishedVersions", () -> rec.chunks.publishedVersions("col", List.of("chunk"), AS_OF))
        );
        for (var entry : calls) {
            var q = rec.capture(entry.run());
            String sql = normalized(q);
            assertTrue(sql.contains("d.lifecycle_status='active'"), entry.name());
            assertTrue(sql.contains("(d.effective_from is null or d.effective_from <= ?::timestamptz)"), entry.name());
            assertTrue(sql.contains("(d.effective_to is null or d.effective_to > ?::timestamptz)"), entry.name());
            assertTrue(asOfBindingCount(q) >= 2, entry.name());
        }
    }

    private record MapEntry(String name, Runnable run) {}

    @Test
    void indexCandidateCtesScanOnlyTheirIndexedTableBeforeGovernanceJoins() {
        var rec = new SqlRecorder();
        assertSingleTableCandidate("searchVectors", rec.capture(() -> rec.chunks.searchVectors("col", "[1,0]", 10, AS_OF)), "ann", "t_knowledge_vector");
        assertSingleTableCandidate("searchKeywordsBm25", rec.capture(() -> rec.chunks.searchKeywordsBm25("kb", "col", "q", 10, 80, AS_OF)), "bm25_hits", "t_knowledge_chunk");
        assertSingleTableCandidate("searchKeywordByTermBm25", rec.capture(() -> rec.chunks.searchKeywordByTermBm25("col", "q", "tax", List.of("c1"), 10, 80, AS_OF)), "bm25_hits", "t_knowledge_chunk");
    }

    @Test
    void candidateCtesAndVectorCountPrefilterServingWindow() {
        var rec = new SqlRecorder();
        for (var entry : List.of(
                new MapEntry("searchVectors", () -> rec.chunks.searchVectors("col", "[1,0]", 10, AS_OF)),
                new MapEntry("searchKeywordsBm25", () -> rec.chunks.searchKeywordsBm25("kb", "col", "q", 10, 80, AS_OF)),
                new MapEntry("searchKeywordByTermBm25", () -> rec.chunks.searchKeywordByTermBm25("col", "q", "tax", List.of("c1"), 10, 80, AS_OF)))) {
            String sql = normalized(rec.capture(entry.run()));
            var candidate = Pattern.compile("with (?:ann|bm25_hits) as (?:materialized )?\\((.*?)\\)(?:, qualified as \\(|\\s+select )").matcher(sql);
            assertTrue(candidate.find(), entry.name());
            String inner = candidate.group(1);
            assertTrue(inner.contains("serving_eligible=true") || inner.contains("serving_eligible = true"), entry.name());
            assertTrue(inner.contains("doc_effective_from_bound <= ?::timestamptz"), entry.name());
            assertTrue(inner.contains("doc_effective_to_bound > ?::timestamptz"), entry.name());
        }
        String countSql = normalized(rec.capture(() -> rec.chunks.hasAtLeastCollectionVectors("col", 10, AS_OF)));
        assertTrue(countSql.contains("serving_eligible=true"));
        assertTrue(countSql.contains("doc_effective_from_bound <= ?::timestamptz"));
        assertTrue(countSql.contains("doc_effective_to_bound > ?::timestamptz"));

        String dfSql = normalized(rec.capture(() -> rec.chunks.countKeywordTermDocs("col", List.of("tax"))));
        assertTrue(dfSql.contains("c.serving_eligible = true"));
        assertTrue(dfSql.contains("c.deleted = 0 and c.enabled = 1 and c.chunk_type <> 'parent_text'"));
        assertTrue(dfSql.contains("limit 500"));
        assertFalse(dfSql.contains("t_knowledge_document"));
    }

    @Test
    void exactVectorWindowScoresBeforeReadingSourceAndKeepsAnUnprojectedFallback() {
        var rec = new SqlRecorder();
        String sql = normalized(rec.capture(() -> rec.chunks.searchVectorsExactInWindow("col", "[1,0]", 10, AS_OF)));
        int candidateStart = sql.indexOf("), candidates as (");
        assertTrue(candidateStart > 0);
        String window = sql.substring(0, candidateStart);
        assertTrue(window.startsWith("with window_vectors as materialized ( select v.id,v.embedding <=>"));
        assertTrue(window.contains("from t_knowledge_vector v where v.collection_name=?"));
        assertTrue(window.contains("v.serving_eligible=true"));
        assertTrue(window.contains("v.doc_effective_from_bound <= ?::timestamptz"));
        assertTrue(window.contains("v.doc_effective_to_bound > ?::timestamptz"));
        assertFalse(window.contains(" join "));

        String candidatesAndHits = sql.substring(candidateStart);
        assertTrue(candidatesAndHits.contains("from window_vectors order by distance,id limit ?"));
        assertTrue(candidatesAndHits.contains("v.collection_name=kb.collection_name"));
        assertTrue(candidatesAndHits.contains("kb.vector_enabled=true and c.chunk_type<>'parent_text'"));
        assertTrue(candidatesAndHits.contains("gp.parse_version=c.parse_version"));
        assertTrue(candidatesAndHits.contains("v.metadata->>'doc_id'=d.id and v.content=c.content"));
        assertTrue(candidatesAndHits.endsWith("order by a.distance,a.id limit ?"));

        String fallback = normalized(rec.capture(() -> rec.chunks.searchVectorsExact("col", "[1,0]", 10, AS_OF)));
        assertFalse(fallback.contains("serving_eligible"));
        assertFalse(fallback.contains("doc_effective_from_bound"));
        assertFalse(fallback.contains("doc_effective_to_bound"));
    }

    @Test
    void keywordFallbackFiltersTheEligibleSetBeforeLimiting() {
        var rec = new SqlRecorder();
        for (var entry : List.of(
                new MapEntry("searchKeywords", () -> rec.chunks.searchKeywords("col", "q", 10, AS_OF)),
                new MapEntry("searchKeywordByTerm", () -> rec.chunks.searchKeywordByTerm("col", "q", "tax", List.of("c1"), 10, AS_OF)))) {
            String sql = normalized(rec.capture(entry.run()));
            String candidates = sql.substring(sql.indexOf("scored as"), sql.indexOf("limit"));
            assertTrue(candidates.contains("d.lifecycle_status='active'"), entry.name());
            assertTrue(candidates.contains("c.published=true and c.parse_version=d.published_parse_version"), entry.name());
            assertTrue(candidates.contains("gp.parse_version=c.parse_version"), entry.name());
            assertTrue(candidates.contains("d.effective_to > ?::timestamptz"), entry.name());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mapsWindowSaturationWithOrWithoutAnEligibleHit(boolean hasHit) {
        var rec = new SqlRecorder();
        rec.returnWindowRow.set(true);
        rec.windowHasHit.set(hasHit);

        List<Bm25Row> mapped = rec.chunks.searchKeywordsBm25("kb", "col", "q", 10, 80, AS_OF);

        assertEquals(1, mapped.size());
        var window = mapped.get(0);
        assertTrue(window.isWindowFull());
        if (hasHit) assertEquals("eligible", window.getHit().id());
        else assertNull(window.getHit());
    }

    @Test
    void feedbackRecallAndRevalidationBindTheRequestTime() {
        var rec = new SqlRecorder();
        for (var entry : List.of(
                new MapEntry("search", () -> rec.patches.search("kb", "q", List.of("interval"), "draft", 10, AS_OF)),
                new MapEntry("searchIntervals", () -> rec.patches.searchIntervals("kb", "m", "[1,0]", 0.5, "draft", 10, AS_OF)),
                new MapEntry("validIds", () -> rec.patches.validIds("kb", List.of("p1"), "draft", AS_OF)))) {
            var q = rec.capture(entry.run());
            String sql = normalized(q);
            assertTrue(sql.contains("documind_current_retrieval_patch_at(?::timestamptz)"), entry.name());
            if (!entry.name().equals("validIds")) {
                assertTrue(sql.contains("documind_retrieval_patch_source_at(?::timestamptz)"), entry.name());
            }
            assertTrue(asOfBindingCount(q) >= 1, entry.name());
        }
    }

    private static void assertSingleTableCandidate(String statement, RecordedSql query, String cte, String table) {
        String sql = normalized(query);
        var candidate = Pattern.compile("with " + cte + " as (?:materialized )?\\((.*?)\\)(?:, qualified as \\(|\\s+select )").matcher(sql);
        assertTrue(candidate.find(), statement);
        String inner = candidate.group(1);
        assertTrue(inner.contains("from " + table + " "), statement);
        assertEquals(1, Pattern.compile("\\bfrom\\b").matcher(inner).results().count(), statement);
        assertFalse(inner.contains(" join "), statement);
        assertFalse(inner.contains("t_knowledge_document"), statement);
        assertTrue(sql.substring(candidate.end()).contains("d.lifecycle_status='active'"), statement);
    }
}
