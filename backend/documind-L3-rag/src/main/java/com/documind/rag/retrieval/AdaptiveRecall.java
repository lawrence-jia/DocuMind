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
            var tasks = new ArrayList<CompletableFuture<Channel>>();
            for (var scope : scopes.values()) for (var query : queries) {
                String collection = scope.collectionName();
                if (scope.vectorEnabled()) tasks.add(submit("vector", () -> {
                    var vector = vectors.computeIfAbsent(new VectorKey(query, scope.embeddingModel()), k ->
                            limits.embedding.call(() -> {
                                var values = embeddings.embed(k.query(), k.model());
                                float[] data = new float[values.size()];
                                for (int i = 0; i < data.length; i++) data[i] = values.get(i);
                                return data;
                            }));
                    check();
                    return limits.database.call(() -> search.search(collection, vector, depth, asOf)).stream()
                            .filter(h -> h.distance() != null && h.distance() <= config.getMaxDistance()).toList();
                }));
                if (scope.keywordEnabled()) tasks.add(submit("bm25", () -> limits.database.call(() -> {
                    var weights = expand ? retrieval.collectLexicalExpansions(scope, query) : Map.<String,Double>of();
                    return weights.isEmpty() ? search.searchKeywords(collection, query, depth, asOf)
                            : search.searchKeywordsExpanded(collection, query, weights, depth, asOf);
                })));
                if (expand) tasks.add(submit("entity", () -> limits.database.call(
                        () -> search.searchEntities(collection, query, depth, asOf))));
            }
            var channels = tasks.stream().map(CompletableFuture::join).toList();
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
                    unique.putIfAbsent(id, hit);
                    scores.merge(id, 1.0 / (config.getRrfK() + ++rank), Double::sum);
                }
            }
            var ranked = unique.values().stream().sorted(Comparator.<Hit>comparingDouble(h -> scores.get(key(h)))
                    .reversed()).limit(100).toList();
            return new Batch(ranked, channels, scores);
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
