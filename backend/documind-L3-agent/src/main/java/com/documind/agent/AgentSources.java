package com.documind.agent;

import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.repository.rerank.ResourceLimiter;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;

/** Resolve scope from the turn and the cited passage, never from model-supplied storage IDs. */
record AgentSources(KnowledgeBaseCatalog catalog, KnowledgeVectorSearchService search, ResourceLimiter limits) {
    private static final Pattern SPLIT_TERMS = Pattern.compile("[\\s,，、;；:：()（）\"“”'‘’]+");
    private static final Set<String> STOP_WORDS = Set.of(
            "the", "and", "for", "with", "from", "that", "this", "what", "when", "where", "which", "who",
            "how", "why", "are", "was", "were", "does", "did", "have", "has", "had", "into", "about",
            "between", "under", "over", "after", "before", "during", "only", "also", "not", "but");

    record ReadResult(List<Hit> hits, String error) {
        static ReadResult ok(List<Hit> hits) { return new ReadResult(hits, null); }
        static ReadResult fail(String error) { return new ReadResult(List.of(), error); }
    }

    String listDocuments(AgentTask task, int limit) {
        var out = new ArrayList<String>();
        int remaining = Math.max(1, Math.min(limit, 50));
        for (String id : task.turn.kbIds()) {
            check(task);
            for (var doc : catalog.listDocuments(id, remaining)) {
                out.add("doc://" + doc.id() + "\t" + doc.name() + "\t" + doc.fileType()
                        + "\tchunks=" + doc.chunkCount()
                        + (doc.summary() == null || doc.summary().isBlank() ? "" : "\t" + doc.summary()));
                if (out.size() >= remaining) return String.join("\n", out);
            }
        }
        return out.isEmpty() ? "当前知识库没有可用文档" : String.join("\n", out);
    }

    ReadResult readDocumentHits(AgentTask task, String handle, String query, int radius, int limit) {
        if (handle == null || !handle.startsWith("doc://")) {
            return ReadResult.fail("请使用 list_documents 返回的 doc:// 文档句柄");
        }
        String docId = handle.substring("doc://".length()).strip();
        if (docId.isBlank()) return ReadResult.fail("文档句柄为空");
        int max = Math.max(1, Math.min(limit, 20));
        int boundedRadius = Math.max(0, Math.min(radius, 4));
        for (String kbId : task.turn.kbIds()) {
            check(task);
            boolean inScope = catalog.listDocuments(kbId, 500).stream().anyMatch(doc -> doc.id().equals(docId));
            if (!inScope) continue;
            var scope = catalog.requireReady(kbId);
            var hits = limits.database.call(() -> search.readDocumentById(scope.collectionName(), docId,
                    query == null ? "" : query.strip(), boundedRadius, task.asOf));
            check(task);
            return ReadResult.ok(hits == null ? List.of() : hits.stream().limit(max).toList());
        }
        return ReadResult.fail("文档不在当前知识库范围内或已不可用");
    }

    List<Hit> graphSearchHits(AgentTask task, String query, int limit) {
        if (query == null || query.isBlank()) return List.of();
        int max = Math.max(1, Math.min(limit, 20));
        var out = new ArrayList<Hit>();
        for (String kbId : task.turn.kbIds()) {
            check(task);
            var scope = catalog.requireReady(kbId);
            var hits = limits.database.call(() -> search.searchEntities(scope.collectionName(), query.strip(), max, task.asOf));
            if (hits != null) out.addAll(hits);
            if (out.size() >= max) break;
        }
        return out.stream().limit(max).toList();
    }

    Optional<List<Hit>> keyword(AgentTask task, String query, int limit) {
        var merged = new LinkedHashMap<String, Hit>();
        boolean enabled = false;
        String cleanQuery = query == null ? "" : query.strip();
        var terms = extractDistinctTerms(cleanQuery);
        for (String id : task.turn.kbIds()) {
            check(task);
            var scope = catalog.requireReady(id);
            if (!scope.keywordEnabled()) continue;
            enabled = true;
            var primary = limits.database.call(() ->
                    search.searchKeywords(scope.collectionName(), cleanQuery, limit, task.asOf));
            if (primary != null) {
                for (Hit h : primary) merged.putIfAbsent(hitKey(h), h);
            }
            // WeKnora-style lexical resilience: if a multi-word query returns too few exact hits,
            // probe its strongest sub-terms and rank by multi-term coverage + exact phrase match.
            if (merged.size() < Math.min(4, limit) && terms.size() >= 2) {
                int subLimit = Math.max(limit, 12);
                for (String term : terms.stream().limit(3).toList()) {
                    check(task);
                    var subHits = limits.database.call(() ->
                            search.searchKeywords(scope.collectionName(), term, subLimit, task.asOf));
                    if (subHits != null) {
                        for (Hit h : subHits) merged.putIfAbsent(hitKey(h), h);
                    }
                }
            }
        }
        check(task);
        if (!enabled) return Optional.empty();
        String lowerQuery = cleanQuery.toLowerCase(Locale.ROOT);
        var ranked = new ArrayList<>(merged.values());
        ranked.sort(Comparator
                .comparing((Hit h) -> !containsIgnoreCase(h.content(), lowerQuery))
                .thenComparing(Comparator.comparingInt((Hit h) -> matchedTermCount(h.content(), terms)).reversed())
                .thenComparing(Hit::score, Comparator.nullsLast(Comparator.reverseOrder())));
        return Optional.of(ranked.stream().limit(limit).toList());
    }

    List<Hit> read(AgentTask task, Hit anchor, String phrase, int radius) {
        check(task);
        if (!task.turn.kbIds().contains(anchor.kbId())) throw new IllegalArgumentException("来源不在当前范围内");
        var scope = catalog.requireReady(anchor.kbId());
        var hits = limits.database.call(() ->
                search.readDocument(scope.collectionName(), anchor, phrase, radius, task.asOf));
        check(task);
        return hits == null ? List.of() : hits;
    }

    private static String hitKey(Hit h) {
        return h.kbId() + ":" + h.chunkId() + ":" + h.publishedParseVersion();
    }

    private static boolean containsIgnoreCase(String content, String lowerNeedle) {
        if (content == null || lowerNeedle.isEmpty()) return false;
        return content.toLowerCase(Locale.ROOT).contains(lowerNeedle);
    }

    private static int matchedTermCount(String content, List<String> terms) {
        if (content == null || terms.isEmpty()) return 0;
        String lower = content.toLowerCase(Locale.ROOT);
        int matched = 0;
        for (String term : terms) {
            if (lower.contains(term.toLowerCase(Locale.ROOT))) matched++;
        }
        return matched;
    }

    static List<String> extractDistinctTerms(String query) {
        if (query == null || query.isBlank()) return List.of();
        var seen = new LinkedHashSet<String>();
        for (String raw : SPLIT_TERMS.split(query.strip())) {
            String t = raw.strip();
            if (t.length() < 2) continue;
            if (STOP_WORDS.contains(t.toLowerCase(Locale.ROOT))) continue;
            seen.add(t);
        }
        var list = new ArrayList<>(seen);
        // Prefer proper nouns / identifiers / longer terms first.
        list.sort(Comparator
                .comparing((String t) -> !hasUpperOrDigit(t))
                .thenComparing(Comparator.comparingInt(String::length).reversed()));
        return list;
    }

    private static boolean hasUpperOrDigit(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isUpperCase(c) || Character.isDigit(c)) return true;
        }
        return false;
    }

    private static void check(AgentTask task) {
        if (AgentEvidence.cancelled(task).getAsBoolean()) throw new CancellationException();
    }
}
