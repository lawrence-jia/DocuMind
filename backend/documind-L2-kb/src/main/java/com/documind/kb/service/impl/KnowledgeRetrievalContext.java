package com.documind.kb.service.impl;

import com.documind.kb.dao.entity.KnowledgeChunkDO;
import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.*;

/**
 * WeKnora merge.go / merge_expand.go semantics, using current source bodies, never stale offsets.
 */
final class KnowledgeRetrievalContext {
    private final KnowledgeChunkMapper chunks;
    private final ObjectMapper json = new ObjectMapper();

    KnowledgeRetrievalContext(KnowledgeChunkMapper chunks) {
        this.chunks = chunks;
    }

    List<Hit> expand(String collection, List<Hit> ranked) {
        var cache = new HashMap<String, KnowledgeChunkDO>();
        load(collection, ranked.stream().map(Hit::chunkId).toList(), cache);
        // A maximum of two parent hops: image -> text -> parent_text.
        for (int hop = 0; hop < 2; hop++)
            load(
                    collection,
                    cache.values().stream()
                            .filter(Objects::nonNull)
                            .map(KnowledgeChunkDO::getParentChunkId)
                            .filter(Objects::nonNull)
                            .toList(),
                    cache);
        var results = new LinkedHashMap<String, Hit>();
        for (var hit : ranked) {
            var seed = cache.get(hit.chunkId());
            if (seed == null || !same(seed, hit.docId(), hit.kbId())) continue;
            var selected = new LinkedHashMap<String, KnowledgeChunkDO>();
            var body = seed;
            var parent = cache.get(seed.getParentChunkId());
            if (parent != null
                    && same(parent, seed.getDocId(), seed.getKbId())
                    && ("text".equals(seed.getChunkType())
                                    && "parent_text".equals(parent.getChunkType())
                            || seed.getChunkType().startsWith("image_")
                                    && "text".equals(parent.getChunkType()))) {
                body = parent;
                var grandparent = cache.get(parent.getParentChunkId());
                if (grandparent != null
                        && same(grandparent, seed.getDocId(), seed.getKbId())
                        && "parent_text".equals(grandparent.getChunkType())) body = grandparent;
            }
            String text = join(body.contextualBody(), seed.contextualBody());
            selected.put(body.getId(), body);
            // Preserve OCR/caption even for a parent consisting solely of image placeholders.
            if (seed.getChunkType().startsWith("image_")) {
                text = join(text, seed.getContent());
                selected.put(seed.getId(), seed);
            }
            if ("text".equals(seed.getChunkType()) && length(text) < 350) {
                String prev = "",
                        next = "",
                        prevId = seed.getPreChunkId(),
                        nextId = seed.getNextChunkId();
                var visited = new HashSet<>(List.of(seed.getId()));
                for (int hop = 0; hop < 20 && length(join(join(prev, text), next)) < 350; hop++) {
                    load(collection, Arrays.asList(prevId, nextId), cache);
                    boolean found = false;
                    var p = cache.get(prevId);
                    var n = cache.get(nextId);
                    if (acceptableNeighbor(p, seed) && visited.add(p.getId())) {
                        prev = join(p.contextualBody(), prev);
                        selected.put(p.getId(), p);
                        prevId = p.getPreChunkId();
                        found = true;
                    } else prevId = null;
                    if (acceptableNeighbor(n, seed) && visited.add(n.getId())) {
                        next = join(next, n.contextualBody());
                        selected.put(n.getId(), n);
                        nextId = n.getNextChunkId();
                        found = true;
                    } else nextId = null;
                    if (!found) break;
                }
                int budget = Math.max(0, 850 - length(text));
                int left = Math.min(length(prev), budget / 2),
                        right = Math.min(length(next), budget - left);
                left = Math.min(length(prev), budget - right);
                text = join(join(suffix(prev, left), text), prefix(next, right));
            }
            // Generated indexes resolve to original evidence; relations remain bounded, document
            // scoped.
            var evidence = ids(seed.getEvidenceChunkIds());
            var relations = ids(seed.getRelationChunks()).stream().limit(8).toList();
            var extra = new ArrayList<>(evidence);
            extra.addAll(relations);
            load(collection, extra, cache);
            if (!evidence.isEmpty()) {
                text = "";
                selected.clear();
            }
            for (String id : extra) {
                var row = cache.get(id);
                if (row != null
                        && same(row, seed.getDocId(), seed.getKbId())
                        && !Set.of("summary", "question").contains(row.getChunkType())) {
                    text = join(text, row.contextualBody());
                    selected.put(row.getId(), row);
                }
            }
            if (text == null || text.isBlank()) continue;
            var locators = new LinkedHashSet<Map<String, Object>>();
            for (var row : selected.values()) locators.addAll(locators(row.getSourceLocators()));
            var result =
                    new Hit(
                            evidence.isEmpty()
                                    ? hit.chunkId()
                                    : selected.keySet().iterator().next(),
                            hit.docId(),
                            hit.kbId(),
                            text,
                            hit.distance(),
                            hit.docName(),
                            hit.fileType(),
                            List.copyOf(locators),
                            hit.sourceType(),
                            hit.score(),
                            List.of(hit.chunkId()),
                            List.copyOf(selected.keySet()));
            String key = hit.kbId() + "/" + hit.docId() + "/" + text;
            var previous = results.get(key);
            if (previous == null) results.put(key, result);
            else {
                var matches = new LinkedHashSet<>(previous.matchedChunkIds());
                matches.add(hit.chunkId());
                results.put(
                        key,
                        new Hit(
                                previous.chunkId(),
                                previous.docId(),
                                previous.kbId(),
                                previous.content(),
                                previous.distance(),
                                previous.docName(),
                                previous.fileType(),
                                previous.sourceLocators(),
                                previous.sourceType(),
                                previous.score(),
                                List.copyOf(matches),
                                previous.contextChunkIds()));
            }
        }
        return consolidate(List.copyOf(results.values()));
    }

    private List<Hit> consolidate(List<Hit> ranked) {
        var output = new ArrayList<Hit>();
        for (var next : ranked) {
            boolean merged = false;
            for (int i = 0; i < output.size(); i++) {
                var previous = output.get(i);
                if (!previous.docId().equals(next.docId()) || !previous.kbId().equals(next.kbId()))
                    continue;
                boolean shared =
                        previous.contextChunkIds().stream()
                                .anyMatch(next.contextChunkIds()::contains);
                boolean forward = overlap(previous.content(), next.content()) >= 10,
                        reverse = overlap(next.content(), previous.content()) >= 10;
                if (!shared
                        && !forward
                        && !reverse
                        && !previous.content().contains(next.content())
                        && !next.content().contains(previous.content())) continue;
                String text =
                        reverse && !forward
                                ? join(next.content(), previous.content())
                                : join(previous.content(), next.content());
                var matches = new LinkedHashSet<>(previous.matchedChunkIds());
                matches.addAll(next.matchedChunkIds());
                var contexts = new LinkedHashSet<>(previous.contextChunkIds());
                contexts.addAll(next.contextChunkIds());
                var locators = new LinkedHashSet<>(previous.sourceLocators());
                locators.addAll(next.sourceLocators());
                output.set(
                        i,
                        new Hit(
                                previous.chunkId(),
                                previous.docId(),
                                previous.kbId(),
                                text,
                                previous.distance(),
                                previous.docName(),
                                previous.fileType(),
                                List.copyOf(locators),
                                previous.sourceType(),
                                previous.score(),
                                List.copyOf(matches),
                                List.copyOf(contexts)));
                merged = true;
                break;
            }
            if (!merged) output.add(next);
        }
        return List.copyOf(output);
    }

    private boolean acceptableNeighbor(KnowledgeChunkDO row, KnowledgeChunkDO seed) {
        return row != null
                && same(row, seed.getDocId(), seed.getKbId())
                && "text".equals(row.getChunkType())
                && Objects.equals(row.getParentChunkId(), seed.getParentChunkId());
    }

    private static boolean same(KnowledgeChunkDO row, String doc, String kb) {
        return Objects.equals(doc, row.getDocId()) && Objects.equals(kb, row.getKbId());
    }

    private void load(String collection, List<String> ids, Map<String, KnowledgeChunkDO> cache) {
        var missing =
                ids.stream()
                        .filter(Objects::nonNull)
                        .filter(id -> !id.isBlank() && !cache.containsKey(id))
                        .distinct()
                        .toList();
        if (missing.isEmpty()) return;
        for (String id : missing) cache.put(id, null);
        for (var row : chunks.eligibleChunks(collection, missing)) cache.put(row.getId(), row);
    }

    private List<String> ids(String value) {
        try {
            return value == null
                    ? List.of()
                    : json.readValue(value, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            throw new IllegalStateException("块关联索引损坏", e);
        }
    }

    private List<Map<String, Object>> locators(String value) {
        try {
            return value == null
                    ? List.of()
                    : json.readValue(value, new TypeReference<List<Map<String, Object>>>() {});
        } catch (Exception e) {
            throw new IllegalStateException("来源定位损坏", e);
        }
    }

    /**
     * Content overlap is verified against current strings; positions are not sufficient after
     * edits.
     */
    static String join(String left, String right) {
        if (left == null || left.isBlank()) return Objects.requireNonNullElse(right, "");
        if (right == null || right.isBlank() || left.contains(right)) return left;
        if (right.contains(left)) return right;
        int size = overlap(left, right);
        if (size >= 10) return left + right.substring(right.offsetByCodePoints(0, size));
        return left + "\n\n" + right;
    }

    // KMP suffix/prefix overlap avoids quadratic scans on repetitive OCR text.
    private static int overlap(String left, String right) {
        int[] a = left.codePoints().toArray(), b = right.codePoints().toArray();
        if (b.length == 0) return 0;
        int[] pi = new int[b.length];
        for (int i = 1, j = 0; i < b.length; i++) {
            while (j > 0 && b[i] != b[j]) j = pi[j - 1];
            if (b[i] == b[j]) j++;
            pi[i] = j;
        }
        int matched = 0;
        for (int i = Math.max(0, a.length - b.length); i < a.length; i++) {
            while (matched > 0 && (matched == b.length || a[i] != b[matched]))
                matched = pi[matched - 1];
            if (matched < b.length && a[i] == b[matched]) matched++;
        }
        return matched;
    }

    private static int length(String text) {
        return text.codePointCount(0, text.length());
    }

    private static String prefix(String text, int count) {
        return text.substring(0, text.offsetByCodePoints(0, count));
    }

    private static String suffix(String text, int count) {
        return text.substring(text.offsetByCodePoints(0, length(text) - count));
    }
}
