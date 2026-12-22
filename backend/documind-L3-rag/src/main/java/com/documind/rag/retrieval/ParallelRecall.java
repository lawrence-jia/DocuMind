package com.documind.rag.retrieval;

import com.documind.kb.service.KnowledgeBaseCatalog.Scope;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.rerank.ResourceLimiter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.*;

/** Per request. Only raw channels run in parallel. Fusion and diagnostics stay on the caller. */
@Slf4j
@RequiredArgsConstructor
final class ParallelRecall {
    private final EmbeddingService embeddings;
    private final KnowledgeVectorSearchService search;
    private final ResourceLimiter limits;
    private final Executor executor;
    private final BooleanSupplier cancelled;
    private final OffsetDateTime asOf;
    private final AtomicReference<RuntimeException> error = new AtomicReference<>();
    private final Map<Key, float[]> vectors = new HashMap<>();

    record Key(String model, String question) {}
    record Channels(List<Hit> dense, List<Hit> keyword, List<Hit> entity, float[] vector) {}

    List<Channels> fetch(Scope scope, List<String> queries, int depth,
                         Function<String, Map<String, Double>> expansions) {
        return fetch(scope, queries, depth, expansions, false, false);
    }

    List<Channels> fetch(Scope scope, List<String> queries, int depth,
                         Function<String, Map<String, Double>> expansions, boolean quick, boolean semanticOnly) {
        error.set(null);
        String collection = scope.collectionName();
        var dense = scope.vectorEnabled() ? submit(() -> dense(scope, queries, depth)) : null;
        boolean useKeywords = !semanticOnly && scope.keywordEnabled();
        boolean useEntities = !semanticOnly && !quick;
        var lexical = new ArrayList<CompletableFuture<List<Hit>>>();
        var entities = new ArrayList<CompletableFuture<List<Hit>>>();
        for (String query : queries) {
            if (useKeywords) lexical.add(submit(() -> limits.database.call(() -> {
                Map<String, Double> weights = quick ? Map.of() : expansions.apply(query);
                return weights.isEmpty() ? search.searchKeywords(collection, query, depth, asOf)
                        : search.searchKeywordsExpanded(collection, query, weights, depth, asOf);
            })));
            if (useEntities) entities.add(submit(() -> limits.database.call(() -> search.searchEntities(collection, query, depth, asOf))));
        }
        var rows = join(dense);
        var results = new ArrayList<Channels>();
        for (int i = 0; i < queries.size(); i++) {
            var keywords = useKeywords ? join(lexical.get(i)) : null;
            var entity = useEntities ? join(entities.get(i)) : List.<Hit>of();
            if (error.get() != null && (rows == null || rows.get(i).isEmpty())
                    && (keywords == null || keywords.isEmpty()) && (entity == null || entity.isEmpty()))
                throw error.get();
            results.add(new Channels(rows == null ? List.of() : rows.get(i),
                    keywords == null ? List.of() : keywords, entity == null ? List.of() : entity,
                    vectors.get(new Key(scope.embeddingModel(), queries.get(i)))));
        }
        return results;
    }

    private List<List<Hit>> dense(Scope scope, List<String> queries, int depth) {
        String model = scope.embeddingModel();
        var missing = queries.stream().distinct().filter(q -> !vectors.containsKey(new Key(model, q))).toList();
        if (!missing.isEmpty()) {
            var batch = missing.size() == 1 ? List.of(embeddings.embed(missing.get(0), model))
                    : embeddings.embedQueries(missing, model);
            for (int i = 0; i < missing.size(); i++) {
                var values = batch.get(i);
                var vector = new float[values.size()];
                for (int j = 0; j < vector.length; j++) vector[j] = values.get(j);
                vectors.put(new Key(model, missing.get(i)), vector);
            }
        }
        check();
        var values = queries.stream().map(q -> vectors.get(new Key(model, q))).toList();
        var rows = limits.database.call(() -> values.size() == 1
                ? List.of(search.search(scope.collectionName(), values.get(0), depth, asOf))
                : search.searchBatch(scope.collectionName(), values, depth, asOf));
        if (rows.size() != queries.size()) throw new IllegalStateException("向量检索批次不完整");
        return rows;
    }

    boolean degraded() { return error.get() != null; }

    private void check() {
        if (cancelled.getAsBoolean()) throw new CancellationException();
    }

    private <T> CompletableFuture<T> submit(Supplier<T> work) {
        return CompletableFuture.supplyAsync(() -> {
            check();
            try { return work.get(); }
            catch (CancellationException cancelled) { throw cancelled; }
            catch (RuntimeException unavailable) {
                error.compareAndSet(null, unavailable);
                log.warn("Recall channel unavailable ({})", unavailable.getClass().getSimpleName());
                return null;
            }
        }, executor);
    }

    private <T> T join(CompletableFuture<T> task) {
        check();
        if (task == null) return null;
        try { return task.join(); }
        catch (CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException cause) throw cause;
            throw failure;
        }
    }
}
