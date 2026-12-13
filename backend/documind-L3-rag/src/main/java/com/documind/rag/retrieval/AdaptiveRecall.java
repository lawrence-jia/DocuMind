package com.documind.rag.retrieval;

import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeBaseCatalog.Scope;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.rag.config.RagChatProperties;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.rerank.ResourceLimiter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** One session per question. All fan-out uses the same scopes and publication time. */
@Service
public class AdaptiveRecall {
    private final KnowledgeBaseCatalog catalog;
    private final KnowledgeVectorSearchService search;
    private final EmbeddingService embeddings;
    private final ResourceLimiter limits;
    private final RagChatProperties config;
    private final RagRetrievalService retrieval;
    private final Executor executor;

    public AdaptiveRecall(KnowledgeBaseCatalog catalog, KnowledgeVectorSearchService search,
                          EmbeddingService embeddings, ResourceLimiter limits, RagChatProperties config,
                          RagRetrievalService retrieval, @Qualifier("ragRecallExecutor") Executor executor) {
        this.catalog = catalog;
        this.search = search;
        this.embeddings = embeddings;
        this.limits = limits;
        this.config = config;
        this.retrieval = retrieval;
        this.executor = executor;
    }

    record VectorKey(String query, String model) {}
    record Channel(String name, List<Hit> hits, long millis, boolean failed) {}
    record Batch(List<Hit> hits, List<Channel> channels, Map<String, Double> scores) {}
    static String key(Hit hit) { return hit.kbId() + ":" + hit.chunkId(); }

    final class Session {
        private final Map<String, Scope> scopes = new LinkedHashMap<>();
        private final Map<VectorKey, float[]> vectors = new ConcurrentHashMap<>();
        private final OffsetDateTime asOf = OffsetDateTime.now(ZoneOffset.UTC);
        private final BooleanSupplier cancelled;

        Session(List<String> ids, BooleanSupplier cancelled) {
            this.cancelled = cancelled;
            ids.forEach(id -> scopes.computeIfAbsent(id, catalog::requireReady));
        }

        private void check() {
            if (cancelled.getAsBoolean()) throw new CancellationException();
        }

        private CompletableFuture<Channel> submit(String name, Supplier<List<Hit>> work) {
            return CompletableFuture.supplyAsync(() -> {
                check();
                long start = System.nanoTime();
                try {
                    return new Channel(name, work.get(), (System.nanoTime() - start) / 1_000_000, false);
                } catch (CancellationException e) { throw e; }
                catch (RuntimeException e) {
                    return new Channel(name, List.of(), (System.nanoTime() - start) / 1_000_000, true);
                }
            }, executor);
        }

        Batch recall(List<String> queries, int depth, boolean expand) {
            var lexicalTasks = new ArrayList<CompletableFuture<Channel>>();
            var vectorTasks = new ArrayList<CompletableFuture<Channel>>();
            // 1. Start embedding prefetch asynchronously so BM25 and entity channels run in parallel.
            boolean hasMissingVectors = scopes.values().stream()
                    .filter(Scope::vectorEnabled)
                    .anyMatch(scope -> queries.stream()
                            .anyMatch(q -> !vectors.containsKey(new VectorKey(q, scope.embeddingModel()))));
            CompletableFuture<Set<String>> vectorReady = hasMissingVectors
                    ? CompletableFuture.supplyAsync(() -> {
                        check();
                        return prefetchVectors(queries);
                    }, executor)
                    : CompletableFuture.completedFuture(Set.of());

            // 2. Submit BM25 and entity channels immediately without waiting for Embedding.
            for (var scope : scopes.values()) {
                String collection = scope.collectionName();
                for (var query : queries) {
                    if (scope.keywordEnabled()) lexicalTasks.add(submit("bm25", () -> limits.database.call(() -> {
                        var weights = expand ? retrieval.collectLexicalExpansions(scope, query) : Map.<String,Double>of();
                        return weights.isEmpty() ? search.searchKeywords(collection, query, depth, asOf)
                                : search.searchKeywordsExpanded(collection, query, weights, depth, asOf);
                    })));
                    if (expand) lexicalTasks.add(submit("entity", () -> limits.database.call(
                            () -> search.searchEntities(collection, query, depth, asOf))));
                }
            }

            // 3. Chain vector search tasks onto vectorReady so only the vector channel waits for Embedding.
            for (var scope : scopes.values()) {
                if (!scope.vectorEnabled()) continue;
                String collection = scope.collectionName();
                String model = scope.embeddingModel();
                var scopeVectorFuture = vectorReady.thenComposeAsync(failedModels -> {
                    check();
                    if (failedModels.contains(model)) {
                        return CompletableFuture.completedFuture(
                                Collections.nCopies(queries.size(), new Channel("vector", List.of(), 0L, true)));
                    }
                    List<float[]> vecs = new ArrayList<>(queries.size());
                    boolean allPresent = true;
                    for (var query : queries) {
                        float[] v = vectors.get(new VectorKey(query, model));
                        if (v == null) {
                            allPresent = false;
                            break;
                        }
                        vecs.add(v);
                    }
                    if (allPresent && vecs.size() > 1) {
                        long start = System.nanoTime();
                        try {
                            var rows = limits.database.call(() -> search.searchBatch(collection, vecs, depth, asOf));
                            long elapsed = (System.nanoTime() - start) / 1_000_000;
                            var out = new ArrayList<Channel>(vecs.size());
                            for (int i = 0; i < vecs.size(); i++) {
                                var hits = i < rows.size() && rows.get(i) != null ? rows.get(i) : List.<Hit>of();
                                var filtered = hits.stream()
                                        .filter(h -> h.distance() != null && h.distance() <= config.getMaxDistance())
                                        .toList();
                                out.add(new Channel("vector", filtered, elapsed, false));
                            }
                            return CompletableFuture.completedFuture(out);
                        } catch (CancellationException e) {
                            throw e;
                        } catch (RuntimeException e) {
                            long elapsed = (System.nanoTime() - start) / 1_000_000;
                            return CompletableFuture.completedFuture(
                                    Collections.nCopies(vecs.size(), new Channel("vector", List.of(), elapsed, true)));
                        }
                    }
                    var perQuery = new ArrayList<CompletableFuture<Channel>>(queries.size());
                    for (var query : queries) {
                        float[] v = vectors.get(new VectorKey(query, model));
                        if (v == null) {
                            perQuery.add(CompletableFuture.completedFuture(new Channel("vector", List.of(), 0L, true)));
                        } else {
                            perQuery.add(submit("vector", () -> {
                                check();
                                return limits.database.call(() -> search.search(collection, v, depth, asOf)).stream()
                                        .filter(h -> h.distance() != null && h.distance() <= config.getMaxDistance())
                                        .toList();
                            }));
                        }
                    }
                    return CompletableFuture.allOf(perQuery.toArray(CompletableFuture[]::new))
                            .thenApply(ignored -> perQuery.stream().map(CompletableFuture::join).toList());
                }, executor);
                for (int i = 0; i < queries.size(); i++) {
                    final int idx = i;
                    vectorTasks.add(scopeVectorFuture.thenApply(list -> list.get(idx)));
                }
            }

            // RRF ties follow first encounter order, independent of which channel finished first.
            var channels = new ArrayList<Channel>(vectorTasks.size() + lexicalTasks.size());
            var vector = vectorTasks.iterator();
            var lexical = lexicalTasks.iterator();
            for (var scope : scopes.values()) {
                for (int i = 0; i < queries.size(); i++) {
                    if (scope.vectorEnabled()) channels.add(vector.next().join());
                    if (scope.keywordEnabled()) channels.add(lexical.next().join());
                    if (expand) channels.add(lexical.next().join());
                }
            }
            check();
            if (!channels.isEmpty() && channels.stream().allMatch(Channel::failed))
                throw new com.documind.foundation.exceptions.ClientException("检索服务暂时不可用");
            var scores = new HashMap<String, Double>();
            var unique = new LinkedHashMap<String, Hit>();
            for (var channel : channels) {
                var seen = new HashSet<String>();
                int rank = 0;
                for (var hit : channel.hits()) {
                    String id = key(hit);
                    if (hit.content().isBlank() || !seen.add(id)) continue;
                    unique.merge(id, hit, (existing, incoming) ->
                            existing.distance() == null && incoming.distance() != null ? incoming : existing);
                    scores.merge(id, 1.0 / (config.getRrfK() + ++rank), Double::sum);
                }
            }
            var ranked = unique.values().stream().sorted(Comparator.<Hit>comparingDouble(h -> scores.get(key(h)))
                    .reversed()).limit(100).toList();
            return new Batch(ranked, channels, scores);
        }

        private Set<String> prefetchVectors(List<String> queries) {
            var missingByModel = new LinkedHashMap<String, LinkedHashSet<String>>();
            for (var scope : scopes.values()) {
                if (!scope.vectorEnabled()) continue;
                String model = scope.embeddingModel();
                for (var query : queries) {
                    var vk = new VectorKey(query, model);
                    if (!vectors.containsKey(vk)) {
                        missingByModel.computeIfAbsent(model, m -> new LinkedHashSet<>()).add(query);
                    }
                }
            }
            var failedModels = new HashSet<String>();
            for (var entry : missingByModel.entrySet()) {
                String model = entry.getKey();
                List<String> texts = List.copyOf(entry.getValue());
                if (texts.isEmpty()) continue;
                check();
                try {
                    // Do not hold limits.embedding before dynamic batching; RoutingEmbeddingService
                    // acquires the downstream concurrency permit after batching.
                    List<List<Float>> batch = texts.size() == 1
                            ? List.of(embeddings.embed(texts.get(0), model))
                            : embeddings.embedQueries(texts, model);
                    for (int i = 0; i < texts.size(); i++) {
                        List<Float> values = batch.get(i);
                        float[] data = new float[values.size()];
                        for (int j = 0; j < data.length; j++) data[j] = values.get(j);
                        vectors.put(new VectorKey(texts.get(i), model), data);
                    }
                } catch (CancellationException e) {
                    throw e;
                } catch (RuntimeException e) {
                    failedModels.add(model);
                }
            }
            return failedModels;
        }

        List<Hit> current(List<Hit> selected, boolean expand) {
            var result = new HashMap<String, Hit>();
            selected.stream().collect(Collectors.groupingBy(Hit::kbId)).forEach((kb, hits) -> {
                check();
                var collection = scopes.get(kb).collectionName();
                var valid = limits.database.call(() -> {
                    var candidates = expand ? search.expand(collection, hits, asOf) : hits;
                    return search.retainCurrent(collection, candidates, asOf);
                });
                for (var hit : valid) {
                    result.put(key(hit), hit);
                    if (expand) hit.matchedChunkIds().forEach(id -> result.put(kb + ":" + id, hit));
                }
            });
            return selected.stream().map(h -> result.get(key(h))).filter(Objects::nonNull).distinct().toList();
        }
    }
}
