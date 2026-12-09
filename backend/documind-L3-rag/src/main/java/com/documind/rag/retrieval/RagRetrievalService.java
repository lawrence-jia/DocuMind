package com.documind.rag.retrieval;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.KbTermExpansionService;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.kb.service.RetrievalPatchService;
import com.documind.kb.service.RetrievalPatchService.Kind;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.service.QueryTermNormalizer;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.rerank.ConfiguredReranker;
import com.documind.repository.rerank.JevDecisionClient;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/** L3 连接已有能力，不另写一套向量 SQL，也不在模型调用外包数据库事务。 */
@Service
public class RagRetrievalService {
    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(RagRetrievalService.class);
    private static final double RERANK_DEGRADE_FLOOR = 0.30;
    private static final double RERANK_DEGRADE_FACTOR = 0.70;
    private static final double SYNONYM_EXPANSION_WEIGHT = 0.60;

    private final KnowledgeBaseCatalog catalog;
    private final EmbeddingService embeddings;
    private final KnowledgeVectorSearchService search;
    private final RagChatProperties properties;
    private final ConfiguredReranker reranker;
    private final Optional<JevDecisionClient> jevClient;
    private final RetrievalPatchService feedback;
    private final Optional<QueryTermNormalizer> termNormalizer;
    private final Optional<KbTermExpansionService> termExpansion;

    public RagRetrievalService(
            KnowledgeBaseCatalog catalog,
            EmbeddingService embeddings,
            KnowledgeVectorSearchService search,
            RagChatProperties properties,
            ConfiguredReranker reranker) {
        this(
                catalog,
                embeddings,
                search,
                properties,
                reranker,
                Optional.empty(),
                null,
                Optional.empty(),
                Optional.empty());
    }

    public RagRetrievalService(
            KnowledgeBaseCatalog catalog,
            EmbeddingService embeddings,
            KnowledgeVectorSearchService search,
            RagChatProperties properties,
            ConfiguredReranker reranker,
            Optional<JevDecisionClient> jevClient) {
        this(
                catalog,
                embeddings,
                search,
                properties,
                reranker,
                jevClient,
                null,
                Optional.empty(),
                Optional.empty());
    }

    public RagRetrievalService(
            KnowledgeBaseCatalog catalog,
            EmbeddingService embeddings,
            KnowledgeVectorSearchService search,
            RagChatProperties properties,
            ConfiguredReranker reranker,
            RetrievalPatchService feedback) {
        this(
                catalog,
                embeddings,
                search,
                properties,
                reranker,
                Optional.empty(),
                feedback,
                Optional.empty(),
                Optional.empty());
    }

    public RagRetrievalService(
            KnowledgeBaseCatalog catalog,
            EmbeddingService embeddings,
            KnowledgeVectorSearchService search,
            RagChatProperties properties,
            ConfiguredReranker reranker,
            Optional<JevDecisionClient> jevClient,
            RetrievalPatchService feedback) {
        this(
                catalog,
                embeddings,
                search,
                properties,
                reranker,
                jevClient,
                feedback,
                Optional.empty(),
                Optional.empty());
    }

    @Autowired
    public RagRetrievalService(
            KnowledgeBaseCatalog catalog,
            EmbeddingService embeddings,
            KnowledgeVectorSearchService search,
            RagChatProperties properties,
            ConfiguredReranker reranker,
            Optional<JevDecisionClient> jevClient,
            RetrievalPatchService feedback,
            Optional<QueryTermNormalizer> termNormalizer,
            Optional<KbTermExpansionService> termExpansion) {
        this.catalog = catalog;
        this.embeddings = embeddings;
        this.search = search;
        this.properties = properties;
        this.reranker = reranker;
        this.jevClient = jevClient;
        this.feedback = feedback;
        this.termNormalizer = termNormalizer;
        this.termExpansion = termExpansion;
    }

    private record EmbeddingKey(String model, String question) {}

    private record WeightedChannel(List<RagEvidence> items, double weight) {}

    private record ScoredEvidence(RagEvidence evidence, double score, double modelScore) {}

    private record Ranking(List<ScoredEvidence> items, boolean modelScored, boolean jevScored) {
        Ranking(List<ScoredEvidence> items, boolean modelScored) {
            this(items, modelScored, false);
        }
    }

    private record RetrievalPass(List<RagEvidence> selected, boolean retry) {}

    private record FallbackOutcome(List<ScoredEvidence> fused, Ranking ranking) {}

    private List<ScoredEvidence> candidates(
            KnowledgeBaseCatalog.Scope scope,
            List<String> questions,
            int recallTopK,
            BooleanSupplier cancelled,
            Map<EmbeddingKey, float[]> queryVectors,
            List<Kind> kinds,
            String draft,
            RetrievalDiagnostics diagnostics,
            OffsetDateTime asOf) {
        if (questions.size() <= 1) {
            return candidatesForQuestions(
                    scope, questions, recallTopK, cancelled, queryVectors, kinds, draft, diagnostics, asOf);
        }
        var futures = new ArrayList<CompletableFuture<List<ScoredEvidence>>>(questions.size());
        for (String q : questions) {
            futures.add(CompletableFuture.supplyAsync(() -> candidatesForQuestions(
                    scope, List.of(q), recallTopK, cancelled, queryVectors, kinds, draft, diagnostics, asOf)));
        }
        var perQueryLists = new ArrayList<List<ScoredEvidence>>(questions.size());
        try {
            for (var future : futures) {
                perQueryLists.add(future.join());
            }
        } catch (CompletionException error) {
            for (var future : futures) {
                future.cancel(true);
            }
            if (error.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw error;
        }
        return interleaveUnique(perQueryLists, 600);
    }

    private List<ScoredEvidence> interleaveUnique(List<List<ScoredEvidence>> lists, int limit) {
        var order = new ArrayList<EvidenceKey>();
        var bestByKey = new LinkedHashMap<EvidenceKey, ScoredEvidence>();
        int maxLen = 0;
        for (var list : lists) maxLen = Math.max(maxLen, list.size());
        for (int i = 0; i < maxLen && order.size() < limit; i++) {
            for (var list : lists) {
                if (i >= list.size()) continue;
                var item = list.get(i);
                var key = EvidenceKey.of(item.evidence());
                var existing = bestByKey.get(key);
                if (existing == null) {
                    order.add(key);
                    bestByKey.put(key, item);
                    if (order.size() >= limit) break;
                } else if (isBetterCandidate(item, existing)) {
                    bestByKey.put(key, item);
                }
            }
        }
        var merged = new ArrayList<ScoredEvidence>(order.size());
        for (var key : order) merged.add(bestByKey.get(key));
        return merged;
    }

    private static boolean isBetterCandidate(ScoredEvidence candidate, ScoredEvidence existing) {
        if (candidate.score() != existing.score()) {
            return candidate.score() > existing.score();
        }
        if (candidate.evidence() instanceof RagEvidence.Vector cv
                && existing.evidence() instanceof RagEvidence.Vector ev
                && cv.hit().distance() != null
                && ev.hit().distance() != null) {
            return cv.hit().distance() < ev.hit().distance();
        }
        return false;
    }

    private List<ScoredEvidence> candidatesForQuestions(
            KnowledgeBaseCatalog.Scope scope,
            List<String> questions,
            int recallTopK,
            BooleanSupplier cancelled,
            Map<EmbeddingKey, float[]> queryVectors,
            List<Kind> kinds,
            String draft,
            RetrievalDiagnostics diagnostics,
            OffsetDateTime asOf) {
        var bestVector = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        var bestKeyword = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        var bestEntity = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        for (String question : questions) {
            checkCancelled(cancelled);
            if (scope.vectorEnabled()) {
                var key = new EmbeddingKey(scope.embeddingModel(), question);
                float[] vector = queryVectors.get(key);
                if (vector == null) {
                    var values = embeddings.embed(key.question(), key.model());
                    float[] result = new float[values.size()];
                    for (int i = 0; i < values.size(); i++) result[i] = values.get(i);
                    queryVectors.putIfAbsent(key, result);
                    vector = result;
                }
                checkCancelled(cancelled);
                for (var hit : search.search(scope.collectionName(), vector, recallTopK, asOf)) {
                    if (hit.distance() != null
                            && Double.isFinite(hit.distance())
                            && hit.distance() <= properties.getMaxDistance())
                        bestVector.merge(
                                hit.chunkId(), hit, (a, b) -> a.distance() <= b.distance() ? a : b);
                }
            }
            if (scope.keywordEnabled()) {
                Map<String, Double> extraTermWeights =
                        collectLexicalExpansions(scope, question, false);
                var keywordHits =
                        extraTermWeights.isEmpty()
                                ? search.searchKeywords(scope.collectionName(), question, recallTopK, asOf)
                                : search.searchKeywordsExpanded(
                                        scope.collectionName(),
                                        question,
                                        extraTermWeights,
                                        recallTopK, asOf);
                for (var hit : keywordHits)
                    bestKeyword.merge(hit.chunkId(), hit, (a, b) -> a.score() >= b.score() ? a : b);
            }
            for (var hit : search.searchEntities(scope.collectionName(), question, recallTopK, asOf))
                bestEntity.merge(hit.chunkId(), hit, (a, b) -> a.score() >= b.score() ? a : b);
        }

        // WeKnora low-recall local keyword query expansion: trigger only when primary keyword channel is sparse
        if (scope.keywordEnabled() && properties.isQueryExpansionEnabled()) {
            if (bestKeyword.size() < properties.getTopK()) {
                int expTopK = Math.min(200, Math.max(recallTopK * 2, properties.getTopK() * 2));
                var seenVariants = new HashSet<String>();
                for (String question : questions) {
                    for (String variant : WeKnoraQueryExpander.expand(question)) {
                        if (!seenVariants.add(variant.toLowerCase())) continue;
                        checkCancelled(cancelled);
                        for (var hit : search.searchKeywords(scope.collectionName(), variant, expTopK, asOf)) {
                            bestKeyword.merge(
                                    hit.chunkId(), hit, (a, b) -> a.score() >= b.score() ? a : b);
                        }
                    }
                }
            }
        }

        var vectors =
                bestVector.values().stream()
                        .sorted(
                                Comparator.comparingDouble(
                                                KnowledgeVectorSearchService.Hit::distance)
                                        .thenComparing(KnowledgeVectorSearchService.Hit::chunkId))
                        .<RagEvidence>map(RagEvidence.Vector::new)
                        .toList();
        var channels =
                new ArrayList<>(
                        List.of(
                                new WeightedChannel(vectors, properties.getRrfVectorWeight()),
                                new WeightedChannel(
                                        byScore(bestKeyword), properties.getRrfKeywordWeight()),
                                new WeightedChannel(
                                        byScore(bestEntity), properties.getRrfKeywordWeight())));
        if (diagnostics != null) {
            diagnostics.record(scope.id() + "/vector", vectors);
            diagnostics.record(scope.id() + "/keyword", channels.get(1).items());
            diagnostics.record(scope.id() + "/entity", channels.get(2).items());
        }
        if (scope.keywordEnabled() && !kinds.isEmpty()) {
            var best = new LinkedHashMap<String, KnowledgeVectorSearchService.Hit>();
            for (String question : questions) {
                checkCancelled(cancelled);
                for (var hit : feedback.search(scope.id(), question, kinds, draft, recallTopK, asOf)) {
                    best.merge(slot(hit), hit, (a, b) -> a.score() >= b.score() ? a : b);
                }
            }
            var hits = byScore(best).stream().limit(recallTopK).toList();
            if (diagnostics != null) diagnostics.record(scope.id() + "/feedback", hits);
            var originals = new HashMap<>(bestEntity);
            originals.putAll(bestKeyword);
            originals.putAll(bestVector);
            var votes =
                    hits.stream()
                            .map(
                                    item -> {
                                        var hit = ((RagEvidence.Vector) item).hit();
                                        var original = originals.get(hit.chunkId());
                                        return original != null
                                                        && Objects.equals(original.publishedParseVersion(), hit.publishedParseVersion())
                                                        && !"feedback_interval"
                                                                .equals(hit.sourceType())
                                                ? new RagEvidence.Vector(original)
                                                : item;
                                    })
                            .toList();
            channels.add(new WeightedChannel(votes, properties.getRrfKeywordWeight()));
        }
        if (scope.vectorEnabled() && kinds.contains(Kind.interval)) {
            var intervals = new LinkedHashMap<String, KnowledgeVectorSearchService.Hit>();
            for (String question : questions) {
                checkCancelled(cancelled);
                float[] vector =
                        queryVectors.get(new EmbeddingKey(scope.embeddingModel(), question));
                for (var hit :
                        feedback.searchIntervals(
                                scope.id(),
                                scope.embeddingModel(),
                                vector,
                                properties.getMaxDistance(),
                                draft,
                                recallTopK, asOf)) {
                    intervals.merge(slot(hit), hit, (a, b) -> a.score() >= b.score() ? a : b);
                }
            }
            var hits = byScore(intervals).stream().limit(recallTopK).toList();
            if (diagnostics != null) diagnostics.record(scope.id() + "/intervalVector", hits);
            channels.add(new WeightedChannel(hits, properties.getRrfVectorWeight()));
        }
        return fuseWeightedChannels(channels, 600);
    }

    private Map<String, Double> collectLexicalExpansions(
            KnowledgeBaseCatalog.Scope scope, String question, boolean allowTermVector) {
        var extra = new LinkedHashMap<String, Double>();
        if (properties.isSynonymExpansionEnabled() && termNormalizer.isPresent()) {
            try {
                for (String term :
                        termNormalizer.get().expandBidirectional(scope.id(), question)) {
                    extra.merge(term, SYNONYM_EXPANSION_WEIGHT, Math::max);
                }
            } catch (RuntimeException failure) {
                log.debug("Query synonym expansion skipped: {}", failure.getMessage());
            }
        }
        if (allowTermVector
                && properties.isTermVectorExpansionEnabled()
                && scope.vectorEnabled()
                && termExpansion.isPresent()) {
            try {
                Map<String, Double> vectorTerms =
                        termExpansion
                                .get()
                                .expandQueryTerms(
                                        scope.collectionName(),
                                        scope.embeddingModel(),
                                        question,
                                        properties.getTermVectorMinSimilarity(),
                                        properties.getTermVectorMaxExpansions());
                if (vectorTerms != null) {
                    for (var entry : vectorTerms.entrySet()) {
                        if (entry.getKey() != null
                                && !entry.getKey().isBlank()
                                && entry.getValue() != null
                                && entry.getValue() > 0.0) {
                            extra.merge(entry.getKey(), entry.getValue(), Math::max);
                        }
                    }
                }
            } catch (RuntimeException failure) {
                log.debug("Vocabulary term-vector expansion skipped: {}", failure.getMessage());
            }
        }
        return extra;
    }

    private List<RagEvidence> byScore(Map<String, KnowledgeVectorSearchService.Hit> hits) {
        return hits.values().stream()
                .sorted(
                        Comparator.comparingDouble(
                                        (KnowledgeVectorSearchService.Hit hit) -> hit.score())
                                .reversed()
                                .thenComparing(KnowledgeVectorSearchService.Hit::chunkId))
                .<RagEvidence>map(RagEvidence.Vector::new)
                .toList();
    }

    private Ranking scoreAndRank(
            List<String> questions,
            List<ScoredEvidence> candidates,
            List<ScoredEvidence> previousEvidence,
            int resultLimit,
            BooleanSupplier cancelled) {
        return scoreAndRank(questions, candidates, previousEvidence, resultLimit, cancelled, false);
    }

    private Ranking scoreAndRank(
            List<String> questions,
            List<ScoredEvidence> candidates,
            List<ScoredEvidence> previousEvidence,
            int resultLimit,
            BooleanSupplier cancelled,
            boolean excludePrior) {
        checkCancelled(cancelled);
        if (candidates.isEmpty()) return new Ranking(List.of(), false);
        boolean isFollowUp = previousEvidence != null && !previousEvidence.isEmpty();
        List<ScoredEvidence> filteredCandidates = candidates;
        if (isFollowUp && excludePrior) {
            var priorKeys = new HashSet<EvidenceKey>(previousEvidence.size());
            for (var prior : previousEvidence) {
                priorKeys.add(EvidenceKey.of(prior.evidence()));
            }
            var fresh = new ArrayList<ScoredEvidence>(candidates.size());
            for (var candidate : candidates) {
                if (!priorKeys.contains(EvidenceKey.of(candidate.evidence()))) {
                    fresh.add(candidate);
                }
            }
            if (!fresh.isEmpty()) {
                filteredCandidates = fresh;
            }
        }
        int rerankCap = isFollowUp ? properties.getFollowUpMaxRerankCandidates() : properties.getMaxRerankCandidates();
        int cap = Math.min(filteredCandidates.size(), Math.max(rerankCap, resultLimit));
        List<ScoredEvidence> pool = filteredCandidates.subList(0, cap);

        if (pool.size() < 2) {
            return new Ranking(pool, false);
        }

        String combinedQuery = String.join("\n", questions);
        List<ConfiguredReranker.Rank> order = List.of();
        boolean usedJev = false;

        if (jevClient.isPresent() && jevClient.get().isEnabled()) {
            try {
                var jevCandidates =
                        pool.stream()
                                .map(
                                        c ->
                                                new JevDecisionClient.Candidate(
                                                        c.evidence().docName(),
                                                        c.evidence().content()))
                                .toList();
                var jevContext =
                        previousEvidence.stream()
                                .map(
                                        e ->
                                                new JevDecisionClient.Evidence(
                                                        e.evidence().docName(),
                                                        e.evidence().content(),
                                                        e.score()))
                                .toList();
                order = jevClient.get().scoreWithContext(combinedQuery, jevCandidates, jevContext);
                usedJev = !order.isEmpty();
            } catch (RuntimeException error) {
                log.warn("JEV 上下文判别未完成，回退至常规 Rerank: {}", error.getMessage());
            }
        }

        if (!usedJev) {
            try {
                order =
                        reranker.rank(
                                combinedQuery,
                                pool.stream().map(c -> rerankPassage(c.evidence())).toList());
            } catch (RuntimeException error) {
                log.warn("Rerank 未完成，使用 RRF 候选排序");
            }
        }
        checkCancelled(cancelled);

        if (order.isEmpty()) {
            int preCollapseCap = Math.min(pool.size(), Math.max(resultLimit * 4, 20));
            return new Ranking(pool.subList(0, preCollapseCap), false);
        }

        var valid =
                order.stream()
                        .filter(r -> r.index() >= 0 && r.index() < pool.size())
                        .toList();
        // JEV 判别式打分呈强两极分布，不能套用常规 Cross-Encoder 的 0.20 硬阈值过滤，否则会误杀二跳桥接句甚至导致 0 召回。
        var passing = usedJev ? valid : applyWeKnoraThreshold(valid);
        if (passing.isEmpty()) {
            return new Ranking(List.of(), true, usedJev);
        }

        boolean crossHop = previousEvidence != null && !previousEvidence.isEmpty();
        var blended = new ArrayList<ScoredEvidence>(passing.size());
        var seenIdx = new HashSet<Integer>();
        for (var row : passing) {
            if (!seenIdx.add(row.index())) continue;
            var base = pool.get(row.index());
            double finalScore =
                    crossHop ? row.score() : compositeScore(row.score(), base.score());
            blended.add(new ScoredEvidence(base.evidence(), finalScore, row.score()));
        }
        // JEV 只返回部分候选时，补齐剩余候选（模型分记 0.0）确保 Top-K 预算不被截断
        if (usedJev && blended.size() < resultLimit) {
            for (int i = 0; i < pool.size(); i++) {
                if (seenIdx.add(i)) {
                    var base = pool.get(i);
                    double finalScore = crossHop ? 0.0 : compositeScore(0.0, base.score());
                    blended.add(new ScoredEvidence(base.evidence(), finalScore, 0.0));
                }
            }
        }
        blended.sort(
                Comparator.comparingDouble(ScoredEvidence::score)
                        .reversed()
                        .thenComparing(
                                Comparator.comparingDouble(ScoredEvidence::modelScore).reversed()));
        if (!usedJev) {
            blended = new ArrayList<>(anchorClearRerankWinner(blended));
        }
        int preCollapseCap = Math.min(blended.size(), Math.max(resultLimit * 4, 20));
        return new Ranking(blended.subList(0, preCollapseCap), true, usedJev);
    }

    /** WeKnora ModelPassage + fitPassages: prepend document title and trim overly long passages. */
    private String rerankPassage(RagEvidence evidence) {
        String content = evidence.content() == null ? "" : evidence.content().strip();
        String title = evidence.docName() == null ? "" : evidence.docName().strip();
        String passage =
                title.isEmpty() || content.startsWith(title) ? content : title + "\n" + content;
        int limit = properties.getRerankMaxPassageChars();
        if (limit > 0 && passage.codePointCount(0, passage.length()) > limit) {
            return passage.substring(0, passage.offsetByCodePoints(0, limit));
        }
        return passage;
    }

    private List<RagEvidence> selectFinalTopK(
            List<ScoredEvidence> collapsed, int resultLimit, boolean allowTop1Anchor) {
        if (collapsed.isEmpty() || resultLimit <= 0) return List.of();
        collapsed = collapsed.stream()
                .map(item -> new ScoredEvidence(item.evidence(),
                        item.score() * authorityMultiplier(item.evidence()), item.modelScore()))
                .sorted(Comparator.comparingDouble(ScoredEvidence::score).reversed()).toList();
        boolean anchored = false;
        if (allowTop1Anchor) {
            var beforeTop = collapsed.get(0);
            collapsed = anchorClearRerankWinner(collapsed);
            anchored = collapsed.get(0) != beforeTop;
        }
        if (properties.isDppDiversityEnabled() && collapsed.size() > 1) {
            var ranked = collapsed.stream().map(ScoredEvidence::evidence).toList();
            return LocalDppReranker.rank(ranked, RagEvidence::content, resultLimit).stream()
                    .limit(resultLimit)
                    .toList();
        }
        List<ScoredEvidence> selected =
                properties.isMmrEnabled() && collapsed.size() > 1
                        ? WeKnoraMmrSelector.select(
                                collapsed,
                                ScoredEvidence::score,
                                item -> item.evidence().content(),
                                resultLimit,
                                properties.getMmrLambda(),
                                anchored)
                        : collapsed.stream().limit(resultLimit).toList();
        return selected.stream().map(ScoredEvidence::evidence).toList();
    }

    private static double authorityMultiplier(RagEvidence evidence) {
        if (evidence instanceof RagEvidence.Vector v && v.hit().authorityTier() != null) {
            // Maximum boost of 3%. Relevance thresholds are applied before governance weighting.
            return 1.0 + (4 - v.hit().authorityTier()) * 0.01;
        }
        return 1.0;
    }

    /**
     * Protects a high-confidence Cross-Encoder winner from being demoted below #1 by RRF baseScore
     * blending or authority multipliers.
     */
    private List<ScoredEvidence> anchorClearRerankWinner(List<ScoredEvidence> items) {
        if (items == null || items.size() < 2) return items;
        int bestIdx = 0;
        double bestModel = items.get(0).modelScore();
        double secondModel = Double.NEGATIVE_INFINITY;
        for (int i = 1; i < items.size(); i++) {
            double ms = items.get(i).modelScore();
            if (ms > bestModel) {
                secondModel = bestModel;
                bestModel = ms;
                bestIdx = i;
            } else if (ms > secondModel) {
                secondModel = ms;
            }
        }
        if (bestIdx == 0) return items;
        if (bestModel >= properties.getRerankTop1AnchorThreshold()
                && (bestModel - secondModel) >= properties.getRerankTop1AnchorMargin()) {
            var reordered = new ArrayList<ScoredEvidence>(items.size());
            reordered.add(items.get(bestIdx));
            for (int i = 0; i < items.size(); i++) {
                if (i != bestIdx) reordered.add(items.get(i));
            }
            return reordered;
        }
        return items;
    }

    /**
     * WeKnora 阈值过滤与阶梯降级 + 动态悬崖裁剪（保留 rerankMinKeep 保底，避免空返伤 Hit Rate）。
     */
    List<ConfiguredReranker.Rank> applyWeKnoraThreshold(
            List<ConfiguredReranker.Rank> scores) {
        if (scores.isEmpty()) return List.of();
        double threshold = properties.getRerankThreshold();
        int minKeep = Math.max(1, properties.getRerankMinKeep());
        var passing = filterByThreshold(scores, threshold);
        if (passing.isEmpty() && threshold > RERANK_DEGRADE_FLOOR) {
            double degraded = Math.max(threshold * RERANK_DEGRADE_FACTOR, RERANK_DEGRADE_FLOOR);
            passing = filterByThreshold(scores, degraded);
        }
        if (passing.isEmpty()) {
            var sortedFallback =
                    scores.stream()
                            .sorted(Comparator.comparingDouble(ConfiguredReranker.Rank::score).reversed())
                            .toList();
            if (sortedFallback.get(0).score() < properties.getRerankFallbackMinScore()) {
                return List.of();
            }
            return sortedFallback.subList(0, Math.min(minKeep, sortedFallback.size()));
        }
        if (passing.size() < minKeep) {
            var present = new HashSet<Integer>(passing.size());
            for (var row : passing) {
                present.add(row.index());
            }
            var sortedAll =
                    scores.stream()
                            .sorted(Comparator.comparingDouble(ConfiguredReranker.Rank::score).reversed())
                            .toList();
            var toppedUp = new ArrayList<ConfiguredReranker.Rank>(passing);
            double floor = properties.getRerankFallbackMinScore();
            for (var row : sortedAll) {
                if (toppedUp.size() >= minKeep) break;
                if (!present.contains(row.index()) && row.score() >= floor) {
                    toppedUp.add(row);
                    present.add(row.index());
                }
            }
            passing = toppedUp;
        }
        double cliffRatio = properties.getRerankCliffRatio();
        if (cliffRatio <= 0.0 || passing.size() <= minKeep) {
            return passing;
        }
        var sorted =
                passing.stream()
                        .sorted(Comparator.comparingDouble(ConfiguredReranker.Rank::score).reversed())
                        .toList();
        double cliffFloor = sorted.get(0).score() * cliffRatio;
        var kept = new ArrayList<ConfiguredReranker.Rank>(sorted.size());
        for (int i = 0; i < sorted.size(); i++) {
            var row = sorted.get(i);
            if (i < minKeep || row.score() >= cliffFloor) {
                kept.add(row);
            }
        }
        return kept;
    }

    private List<ConfiguredReranker.Rank> filterByThreshold(
            List<ConfiguredReranker.Rank> scores, double threshold) {
        var out = new ArrayList<ConfiguredReranker.Rank>();
        for (var row : scores) {
            if (row.score() >= threshold) out.add(row);
        }
        return out;
    }

    /** WeKnora CompositeScore: clamp(0.6 * modelScore + 0.3 * baseScore + 0.1 * 1.0, 0, 1). */
    private static double compositeScore(double modelScore, double baseScore) {
        double composite = 0.6 * modelScore + 0.3 * baseScore + 0.1;
        return Math.min(1.0, Math.max(0.0, composite));
    }

    public record Target(String kbId, List<String> questions, int topK) {}

    public List<RagEvidence> retrieveRouted(
            List<Target> targets, BooleanSupplier cancelled) {
        return retrieveRouted(targets, cancelled, properties.getFeedbackKinds(), null, null);
    }

    public List<RagEvidence> retrieveRouted(
            List<Target> targets,
            BooleanSupplier cancelled,
            List<Kind> kinds,
            String draft,
            RetrievalDiagnostics diagnostics) {
        return retrieveRouted(targets, cancelled, kinds, draft, diagnostics, null);
    }

    public List<RagEvidence> retrieveRouted(
            List<Target> targets,
            BooleanSupplier cancelled,
            List<Kind> kinds,
            String draft,
            RetrievalDiagnostics diagnostics,
            OffsetDateTime evaluationAsOf) {
        return retrieveRouted(targets, cancelled, kinds, draft, diagnostics, evaluationAsOf, List.of(), null);
    }

    public List<RagEvidence> retrieveRouted(
            List<Target> targets,
            BooleanSupplier cancelled,
            List<Kind> kinds,
            String draft,
            RetrievalDiagnostics diagnostics,
            OffsetDateTime evaluationAsOf,
            List<RagEvidence> priorEvidence,
            String gapContext) {
        OffsetDateTime asOf = evaluationAsOf != null ? evaluationAsOf : OffsetDateTime.now(ZoneOffset.UTC);
        if (targets.isEmpty() || targets.size() > 6) throw new ClientException("检索范围不合法");
        var scopes = new LinkedHashMap<String, KnowledgeBaseCatalog.Scope>();
        for (var target : targets) {
            if (target.questions().isEmpty()
                    || target.questions().size() > properties.getMaxSearchQuestions())
                throw new ClientException("检索问题数量不合法");
            target.questions().forEach(this::validateQuestion);
            scopes.computeIfAbsent(target.kbId(), catalog::requireReady);
        }
        var queryVectors = new ConcurrentHashMap<EmbeddingKey, float[]>();
        var pass = retrievePass(targets, scopes, cancelled, kinds, draft, diagnostics, asOf, queryVectors, true, priorEvidence, gapContext);
        if (pass.retry()) {
            pass = retrievePass(targets, scopes, cancelled, kinds, draft, diagnostics, asOf, queryVectors, false, priorEvidence, gapContext);
        }
        var selected = pass.selected();
        if (diagnostics != null) {
            diagnostics.record("selected", selected);
            try {
                diagnostics.resolve(feedback);
            } catch (RuntimeException error) {
                log.warn("无法读取诊断来源位置", error);
            }
        }
        return selected;
    }

    private RetrievalPass retrievePass(
            List<Target> targets, Map<String, KnowledgeBaseCatalog.Scope> scopes, BooleanSupplier cancelled,
            List<Kind> kinds, String draft, RetrievalDiagnostics diagnostics, OffsetDateTime asOf,
            Map<EmbeddingKey, float[]> queryVectors, boolean allowRetry,
            List<RagEvidence> priorEvidence, String gapContext) {
        var questions = new LinkedHashSet<String>();
        var channels = new ArrayList<List<RagEvidence>>();
        List<ScoredEvidence> singleKbResult = List.of();
        int resultLimit = properties.getTopK();
        for (var target : targets) {
            questions.addAll(target.questions());
            int limit = target.topK() <= 0 ? properties.getTopK() : Math.min(100, target.topK());
            if (targets.size() == 1) resultLimit = limit;
            int recallDepth = Math.min(200, Math.max(limit, properties.getEmbeddingTopK()));
            var perKb =
                    candidates(
                            scopes.get(target.kbId()),
                            target.questions(),
                            recallDepth,
                            cancelled,
                            queryVectors,
                            kinds,
                            draft,
                            diagnostics, asOf);
            if (targets.size() == 1) {
                singleKbResult = perKb;
            } else {
                channels.add(perKb.stream().map(ScoredEvidence::evidence).toList());
            }
        }
        var questionList = List.copyOf(questions);
        var rankQuestions = new ArrayList<String>(questionList.size() + 1);
        if (gapContext != null && !gapContext.isBlank() && jevClient.isPresent() && jevClient.get().isEnabled()) {
            rankQuestions.add(gapContext.strip());
        }
        rankQuestions.addAll(questionList);
        var priorScored = priorEvidence == null || priorEvidence.isEmpty()
                ? List.<ScoredEvidence>of()
                : priorEvidence.stream()
                        .limit(5)
                        .map(e -> new ScoredEvidence(e, 1.0, 1.0))
                        .toList();
        var fused = targets.size() == 1 ? singleKbResult : fuseChannels(channels, 600);
        if (diagnostics != null) fused = fused.subList(0, diagnostics.admitted(fused.size()));
        if (priorScored.isEmpty()) {
            fused = expandCandidatesBeforeRerank(scopes, questionList, fused, cancelled, asOf);
        }
        var initialRanking = scoreAndRank(rankQuestions, fused, priorScored, resultLimit, cancelled, !priorScored.isEmpty());
        var fallbackOutcome =
                maybeRunTable1Fallback(
                        targets, scopes, questionList, fused, initialRanking, resultLimit, cancelled, asOf);
        var effectiveFused = fallbackOutcome.fused();
        var effectiveInitialRanking = fallbackOutcome.ranking();
        boolean skipInternalMultihop = !priorScored.isEmpty()
                || shouldSkipMultihop(questionList, effectiveInitialRanking);
        var scored =
                skipInternalMultihop
                        ? effectiveInitialRanking.items()
                        : runMultihopExpansion(
                                scopes,
                                questionList,
                                effectiveFused,
                                effectiveInitialRanking.items(),
                                resultLimit,
                                cancelled, asOf);
        var collapsed = expandAndCollapseParentSlots(scopes, scored, cancelled, asOf);
        if (diagnostics != null) {
            diagnostics.record(
                    "fused", effectiveFused.stream().map(ScoredEvidence::evidence).toList());
            diagnostics.record("reranked", scored.stream().map(ScoredEvidence::evidence).toList());
            diagnostics.record(
                    "collapsed", collapsed.stream().map(ScoredEvidence::evidence).toList());
        }
        var current = retainCurrent(scopes, collapsed, draft, asOf, cancelled);
        var selected =
                selectFinalTopK(current, resultLimit, !effectiveInitialRanking.jevScored()).stream()
                        .filter(item -> item.content() != null && !item.content().isBlank())
                        .toList();
        boolean retry = allowRetry && selected.size() < resultLimit
                && hasPublicationDrift(scopes, scored, current, asOf, cancelled);
        return new RetrievalPass(selected, retry);
    }

    private record Publication(String kbId, String docId, long version) {}

    private boolean hasPublicationDrift(Map<String, KnowledgeBaseCatalog.Scope> scopes, List<ScoredEvidence> ranked,
            List<ScoredEvidence> current, OffsetDateTime asOf, BooleanSupplier cancelled) {
        var checked = new HashSet<Publication>();
        for (var item : current) {
            if (item.evidence() instanceof RagEvidence.Vector evidence
                    && evidence.hit().publishedParseVersion() != null) {
                var hit = evidence.hit();
                checked.add(new Publication(hit.kbId(), hit.docId(), hit.publishedParseVersion()));
            }
        }
        // Expansion can discard a seed whose chunks were retired. Check the original ranked hits.
        var rejected = new LinkedHashMap<String, List<KnowledgeVectorSearchService.Hit>>();
        for (var item : ranked) {
            if (item.evidence() instanceof RagEvidence.Vector evidence
                    && evidence.hit().publishedParseVersion() != null) {
                var hit = evidence.hit();
                if (checked.add(new Publication(hit.kbId(), hit.docId(), hit.publishedParseVersion()))) {
                    rejected.computeIfAbsent(hit.kbId(), key -> new ArrayList<>()).add(hit);
                }
            }
        }
        for (var entry : rejected.entrySet()) {
            checkCancelled(cancelled);
            var scope = scopes.get(entry.getKey());
            if (search.hasPublishedVersionDrift(scope.collectionName(), entry.getValue(), asOf)) return true;
        }
        return false;
    }

    private boolean needsTable1Fallback(
            List<String> questions, List<ScoredEvidence> fused, Ranking initialRanking) {
        double threshold = properties.getTermVectorFallbackThreshold();
        if (!properties.isTermVectorExpansionEnabled()
                || termExpansion.isEmpty()
                || threshold <= 0.0) {
            return false;
        }
        if (initialRanking.items().isEmpty() || fused.size() < 3) {
            return true;
        }
        if (initialRanking.modelScored()) {
            double topModelScore = initialRanking.items().get(0).modelScore();
            if (!Double.isFinite(topModelScore) || topModelScore < threshold) {
                return true;
            }
            if (questions != null
                    && questions.size() > 1
                    && topModelScore < properties.getMultihopSkipThreshold()) {
                double secondModelScore =
                        initialRanking.items().size() < 2
                                ? 0.0
                                : initialRanking.items().get(1).modelScore();
                return !Double.isFinite(secondModelScore) || secondModelScore < 0.30;
            }
        }
        return false;
    }

    /** Runs Table 1 vector-term expansion only when first-pass ranking is empty or low-confidence. */
    private FallbackOutcome maybeRunTable1Fallback(
            List<Target> targets,
            Map<String, KnowledgeBaseCatalog.Scope> scopes,
            List<String> questionList,
            List<ScoredEvidence> fused,
            Ranking initialRanking,
            int resultLimit,
            BooleanSupplier cancelled,
            OffsetDateTime asOf) {
        if (!needsTable1Fallback(questionList, fused, initialRanking)) {
            return new FallbackOutcome(fused, initialRanking);
        }
        var existingChunkIds = new HashSet<String>(fused.size());
        for (var item : fused) {
            if (item.evidence() instanceof RagEvidence.Vector v) {
                existingChunkIds.add(v.hit().chunkId());
            }
        }
        var rescued = new ArrayList<ScoredEvidence>();
        for (var target : targets) {
            checkCancelled(cancelled);
            var scope = scopes.get(target.kbId());
            if (scope == null
                    || !scope.keywordEnabled()
                    || !scope.vectorEnabled()
                    || target.questions().isEmpty()) {
                continue;
            }
            String primaryQuestion = target.questions().get(0);
            Map<String, Double> vectorTerms = Map.of();
            try {
                vectorTerms =
                        termExpansion
                                .get()
                                .expandQueryTerms(
                                        scope.collectionName(),
                                        scope.embeddingModel(),
                                        primaryQuestion,
                                        properties.getTermVectorMinSimilarity(),
                                        properties.getTermVectorMaxExpansions());
            } catch (RuntimeException failure) {
                log.debug("Vocabulary term-vector fallback skipped: {}", failure.getMessage());
            }
            if (vectorTerms == null || vectorTerms.isEmpty()) {
                continue;
            }
            int limit = target.topK() <= 0 ? properties.getTopK() : Math.min(100, target.topK());
            int recallDepth = Math.min(200, Math.max(limit, properties.getEmbeddingTopK()));
            var hits =
                    search.searchKeywordsExpanded(
                            scope.collectionName(), primaryQuestion, vectorTerms, recallDepth, asOf);
            if (hits == null) {
                continue;
            }
            int rank = 0;
            for (var hit : hits) {
                if (existingChunkIds.add(hit.chunkId())) {
                    double prior = 0.5 / (1.0 + rank);
                    rescued.add(new ScoredEvidence(new RagEvidence.Vector(hit), prior, 0.0));
                    rank++;
                }
            }
        }
        double initialTopScore =
                initialRanking.items().isEmpty()
                        ? 0.0
                        : initialRanking.items().get(0).modelScore();
        log.info(
                "Table 1 词表兜底扩词触发: initialTopScore={}, initialCandidates={}, rescuedCandidates={}",
                initialTopScore,
                fused.size(),
                rescued.size());
        if (rescued.isEmpty()) {
            return new FallbackOutcome(fused, initialRanking);
        }
        int keepExisting = Math.min(15, fused.size());
        int keepRescued = Math.min(15, rescued.size());
        var mergedCandidates = new ArrayList<ScoredEvidence>(fused.size() + rescued.size());
        mergedCandidates.addAll(fused.subList(0, keepExisting));
        mergedCandidates.addAll(rescued.subList(0, keepRescued));
        if (fused.size() < properties.getMaxRerankCandidates()) {
            if (keepExisting < fused.size()) {
                mergedCandidates.addAll(fused.subList(keepExisting, fused.size()));
            }
            if (keepRescued < rescued.size()) {
                mergedCandidates.addAll(rescued.subList(keepRescued, rescued.size()));
            }
        }
        var fallbackRanking =
                scoreAndRank(questionList, mergedCandidates, List.of(), resultLimit, cancelled);
        if (fallbackRanking.items().isEmpty()) {
            return new FallbackOutcome(fused, initialRanking);
        }
        return new FallbackOutcome(List.copyOf(mergedCandidates), fallbackRanking);
    }

    private List<ScoredEvidence> expandCandidatesBeforeRerank(
            Map<String, KnowledgeBaseCatalog.Scope> scopes,
            List<String> questions,
            List<ScoredEvidence> fused,
            BooleanSupplier cancelled,
            OffsetDateTime asOf) {
        if (!properties.isPreRerankExpansionEnabled() || fused.isEmpty()) {
            return fused;
        }
        var seenChunkIds = new HashSet<String>();
        for (var item : fused) {
            if (item.evidence() instanceof RagEvidence.Vector v) {
                seenChunkIds.add(v.hit().chunkId());
            }
        }
        var seedsByKb = new LinkedHashMap<String, List<KnowledgeVectorSearchService.ExpansionSeed>>();
        int picked = 0;
        int maxSeeds = properties.getPreRerankSeedCount();
        for (var item : fused) {
            if (picked >= maxSeeds) break;
            if (item.evidence() instanceof RagEvidence.Vector v) {
                seedsByKb
                        .computeIfAbsent(v.kbId(), id -> new ArrayList<>())
                        .add(new KnowledgeVectorSearchService.ExpansionSeed(
                                v.hit().chunkId(), v.content(), item.score()));
                picked++;
            }
        }
        if (seedsByKb.isEmpty()) {
            return fused;
        }
        String primaryQuestion = String.join(" ", questions);
        int candidateCap = properties.getPreRerankCandidateLimit();
        var newHits = new ArrayList<ScoredEvidence>(candidateCap);
        for (var entry : seedsByKb.entrySet()) {
            checkCancelled(cancelled);
            var scope = scopes.get(entry.getKey());
            if (scope == null || !scope.keywordEnabled()) continue;
            var expanded = search.expandByTerms(
                    scope.collectionName(),
                    primaryQuestion,
                    entry.getValue(),
                    seenChunkIds,
                    properties.getPreRerankTermLimit(),
                    candidateCap,
                    asOf);
            if (expanded == null) continue;
            int rank = 0;
            for (var hit : expanded) {
                if (newHits.size() >= candidateCap) break;
                if (seenChunkIds.add(hit.chunkId())) {
                    double basePrior = 0.5 / (1.0 + rank);
                    newHits.add(new ScoredEvidence(new RagEvidence.Vector(hit), basePrior, 0.0));
                    rank++;
                }
            }
            if (newHits.size() >= candidateCap) break;
        }
        if (newHits.isEmpty()) {
            return fused;
        }
        int maxCand = Math.max(1, properties.getMaxRerankCandidates());
        int prefixLen = Math.min(fused.size(), Math.max(1, maxCand - newHits.size()));
        var merged = new ArrayList<ScoredEvidence>(fused.size() + newHits.size());
        merged.addAll(fused.subList(0, prefixLen));
        merged.addAll(newHits);
        if (prefixLen < fused.size()) {
            merged.addAll(fused.subList(prefixLen, fused.size()));
        }
        return List.copyOf(merged);
    }

    private List<ScoredEvidence> runMultihopExpansion(
            Map<String, KnowledgeBaseCatalog.Scope> scopes,
            List<String> questions,
            List<ScoredEvidence> initialFused,
            List<ScoredEvidence> currentScored,
            int resultLimit,
            BooleanSupplier cancelled, OffsetDateTime asOf) {
        int maxHops = Math.min(2, properties.getMultihopMaxHops());
        // 智能体/Direct-Plus 模式由外部编排器规划多跳检索，跳过静态多跳扩展以避免嵌套 Rerank
        if (!properties.isMultihopExpansionEnabled()
                || properties.isMinimalAgentEnabled()
                || properties.isAgenticRetrievalEnabled()
                || maxHops <= 0
                || currentScored.isEmpty()) {
            return currentScored;
        }
        String primaryQuestion = String.join(" ", questions);
        var protectedHits =
                currentScored.subList(0, Math.min(5, currentScored.size()));
        var seenChunkIds = new HashSet<String>();
        for (var item : initialFused) {
            if (item.evidence() instanceof RagEvidence.Vector v) {
                seenChunkIds.add(v.hit().chunkId());
            }
        }
        var expandedSeedIds = new HashSet<String>();
        var carried = new LinkedHashMap<EvidenceKey, ScoredEvidence>();
        var scored = currentScored;

        for (int hop = 1; hop <= maxHops; hop++) {
            checkCancelled(cancelled);
            var seedsByKb =
                    new LinkedHashMap<String, List<KnowledgeVectorSearchService.ExpansionSeed>>();
            int picked = 0;
            for (var item : scored) {
                if (picked >= properties.getMultihopSeedCount()) break;
                if (item.evidence() instanceof RagEvidence.Vector v
                        && expandedSeedIds.add(v.hit().chunkId())) {
                    seedsByKb
                            .computeIfAbsent(v.kbId(), id -> new ArrayList<>())
                            .add(
                                    new KnowledgeVectorSearchService.ExpansionSeed(
                                            v.hit().chunkId(), v.content(), item.score()));
                    carried.putIfAbsent(EvidenceKey.of(v), item);
                    picked++;
                }
            }
            if (seedsByKb.isEmpty()) break;

            var newHits = new ArrayList<ScoredEvidence>();
            for (var entry : seedsByKb.entrySet()) {
                checkCancelled(cancelled);
                var scope = scopes.get(entry.getKey());
                if (scope == null || !scope.keywordEnabled()) continue;
                var expanded =
                        search.expandByTerms(
                                scope.collectionName(),
                                primaryQuestion,
                                entry.getValue(),
                                seenChunkIds,
                                properties.getMultihopTermLimit(),
                                properties.getMultihopCandidateLimit(), asOf);
                if (expanded == null) continue;
                int rank = 0;
                for (var hit : expanded) {
                    if (seenChunkIds.add(hit.chunkId())) {
                        double basePrior = 0.5 / (1.0 + rank);
                        newHits.add(new ScoredEvidence(new RagEvidence.Vector(hit), basePrior, 0.0));
                        rank++;
                    }
                }
            }
            if (newHits.isEmpty()) break;

            var poolMap = new LinkedHashMap<EvidenceKey, ScoredEvidence>();
            for (var item : protectedHits) poolMap.putIfAbsent(EvidenceKey.of(item.evidence()), item);
            for (var entry : carried.entrySet()) poolMap.putIfAbsent(entry.getKey(), entry.getValue());
            for (var item : scored) {
                if (poolMap.size() >= 20) break;
                poolMap.putIfAbsent(EvidenceKey.of(item.evidence()), item);
            }
            for (var item : newHits) poolMap.putIfAbsent(EvidenceKey.of(item.evidence()), item);

            var contextEvidence = scored.subList(0, Math.min(10, scored.size()));
            var nextRanking =
                    scoreAndRank(
                            questions,
                            List.copyOf(poolMap.values()),
                            contextEvidence,
                            resultLimit,
                            cancelled);
            if (!nextRanking.items().isEmpty()) {
                scored = nextRanking.items();
            }
        }
        return scored;
    }

    private boolean shouldSkipMultihop(List<String> questions, Ranking initialRanking) {
        double threshold = properties.getMultihopSkipThreshold();
        if (threshold <= 0.0 || !initialRanking.modelScored() || initialRanking.items().isEmpty()) {
            return false;
        }
        if (questions.size() > 1) {
            return false;
        }
        double topModelScore = initialRanking.items().get(0).modelScore();
        boolean skip = Double.isFinite(topModelScore) && topModelScore >= threshold;
        if (skip) {
            log.debug(
                    "跳过多跳词项扩展：单问题首轮精排 Top-1 分数 {} >= 门控阈值 {}",
                    topModelScore,
                    threshold);
        }
        return skip;
    }

    /**
     * WeKnora ParentSlotAggregation: resolve parent/context chunks and collapse sibling slots
     * before Top-K.
     */
    private List<ScoredEvidence> expandAndCollapseParentSlots(
            Map<String, KnowledgeBaseCatalog.Scope> scopes,
            List<ScoredEvidence> ranked,
            BooleanSupplier cancelled,
            OffsetDateTime asOf) {
        if (ranked.isEmpty()) return List.of();
        var seedsByKb = new LinkedHashMap<String, List<KnowledgeVectorSearchService.Hit>>();
        for (var item : ranked) {
            if (item.evidence() instanceof RagEvidence.Vector vector && !isFeedback(vector.hit())) {
                seedsByKb.computeIfAbsent(vector.kbId(), id -> new ArrayList<>()).add(vector.hit());
            }
        }

        var expandedBySeed = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        for (var entry : seedsByKb.entrySet()) {
            checkCancelled(cancelled);
            String collection = scopes.get(entry.getKey()).collectionName();
            for (var hit : search.expand(collection, entry.getValue(), asOf))
                for (String id : hit.matchedChunkIds()) expandedBySeed.put(seedSlot(hit, id), hit);
        }

        // Collapse hits that resolve to the same parent/canonical chunkId, keeping the highest score.
        var bySlot = new LinkedHashMap<String, ScoredEvidence>();
        for (var item : ranked) {
            if (item.evidence() instanceof RagEvidence.Vector seed) {
                var hit =
                        isFeedback(seed.hit())
                                ? seed.hit()
                                : expandedBySeed.get(seedSlot(seed.hit(), seed.hit().chunkId()));
                if (hit == null || hit.content() == null || hit.content().isBlank()) continue;
                String slotKey = slot(hit);
                bySlot.merge(
                        slotKey,
                        new ScoredEvidence(new RagEvidence.Vector(hit), item.score(), item.modelScore()),
                        (existing, incoming) ->
                                incoming.score() > existing.score() ? incoming : existing);
            } else {
                bySlot.putIfAbsent("raw:" + System.identityHashCode(item), item);
            }
        }
        return List.copyOf(bySlot.values());
    }

    private List<ScoredEvidence> retainCurrent(
            Map<String, KnowledgeBaseCatalog.Scope> scopes, List<ScoredEvidence> ranked,
            String draft, OffsetDateTime asOf, BooleanSupplier cancelled) {
        var patchesByKb = new LinkedHashMap<String, Set<String>>();
        for (var item : ranked) {
            var hit = ((RagEvidence.Vector) item.evidence()).hit();
            if (isFeedback(hit)) {
                patchesByKb.computeIfAbsent(hit.kbId(), key -> new HashSet<>()).add(patchId(hit));
            }
        }
        var currentPatches = new HashMap<String, Set<String>>();
        patchesByKb.forEach((kb, ids) -> {
            checkCancelled(cancelled);
            currentPatches.put(kb, feedback.validIds(kb, ids, draft, asOf));
        });

        // Ordinary hits and feedback excerpts from a KB share one final source snapshot.
        var hitsByKb = new LinkedHashMap<String, List<KnowledgeVectorSearchService.Hit>>();
        for (var item : ranked) {
            var hit = ((RagEvidence.Vector) item.evidence()).hit();
            if (!isFeedback(hit) || currentPatches.get(hit.kbId()).contains(patchId(hit))) {
                hitsByKb.computeIfAbsent(hit.kbId(), key -> new ArrayList<>()).add(hit);
            }
        }
        var currentHits = new HashSet<KnowledgeVectorSearchService.Hit>();
        hitsByKb.forEach((kb, hits) -> {
            checkCancelled(cancelled);
            currentHits.addAll(search.retainCurrent(scopes.get(kb).collectionName(), hits, asOf));
        });
        return ranked.stream()
                .filter(item -> currentHits.contains(((RagEvidence.Vector) item.evidence()).hit()))
                .toList();
    }

    private static String seedSlot(KnowledgeVectorSearchService.Hit hit, String id) {
        return hit.kbId() + ":" + id + ":" + hit.publishedParseVersion();
    }

    private static String patchId(KnowledgeVectorSearchService.Hit hit) {
        var locators = hit.sourceLocators();
        return (String) locators.get(locators.size() - 1).get("patchId");
    }

    private static boolean isFeedback(KnowledgeVectorSearchService.Hit hit) {
        return hit.sourceType() != null && hit.sourceType().startsWith("feedback_");
    }

    private static String slot(KnowledgeVectorSearchService.Hit hit) {
        String key = seedSlot(hit, hit.chunkId());
        if ("feedback_interval".equals(hit.sourceType())) {
            return key + ":" + hit.contextChunkIds() + ":" + hit.content();
        }
        return key;
    }

    private void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) throw new CancellationException("任务已结束");
    }

    /** RRF 合并通道名次，保留归一化检索分（[0, 1]）。 */
    private List<ScoredEvidence> fuseChannels(List<List<RagEvidence>> channels, int topK) {
        return fuseWeightedChannels(
                channels.stream().map(c -> new WeightedChannel(c, 1.0)).toList(), topK);
    }

    /** WeKnora 加权 RRF：score += weight / (rrfK + rank)，并归一化到 [0, 1] 供 CompositeScore 融合。 */
    private List<ScoredEvidence> fuseWeightedChannels(List<WeightedChannel> channels, int topK) {
        int rrfK = Math.max(1, properties.getRrfK());
        var candidates = new LinkedHashMap<EvidenceKey, RagEvidence>();
        var scores = new HashMap<EvidenceKey, Double>();
        for (var channel : channels) {
            if (channel.weight() <= 0.0) continue;
            var seen = new HashSet<EvidenceKey>();
            var items = channel.items();
            for (int i = 0; i < items.size(); i++) {
                var item = items.get(i);
                var key = EvidenceKey.of(item);
                if (!seen.add(key)) continue; // 同一路的重复正文不能额外投票。
                // 仅同库同文档且正文完全一致才合并；先放向量，保留真实业务块及原 distance。
                candidates.putIfAbsent(key, item);
                scores.merge(key, channel.weight() / (rrfK + i + 1), Double::sum);
            }
        }
        var ranked = new ArrayList<>(candidates.entrySet());
        // List.sort 稳定，等分沿用通道及原名次的确定顺序。
        ranked.sort(
                Comparator.comparingDouble(
                                (Map.Entry<EvidenceKey, RagEvidence> entry) ->
                                        scores.get(entry.getKey()))
                        .reversed());
        double maxScore = ranked.isEmpty() ? 0.0 : scores.getOrDefault(ranked.get(0).getKey(), 0.0);
        return ranked.stream()
                .limit(topK)
                .map(
                        entry -> {
                            double raw = scores.getOrDefault(entry.getKey(), 0.0);
                            double normalized = maxScore > 0.0 ? raw / maxScore : 0.0;
                            return new ScoredEvidence(entry.getValue(), normalized, raw);
                        })
                .toList();
    }

    private void validateQuestion(String question) {
        if (question == null
                || question.isBlank()
                || question.codePointCount(0, question.length()) > 2000)
            throw new ClientException("问题不能为空且不能超过 2000 字符");
    }

    private record EvidenceKey(String kbId, String docId, Long version, String content) {
        static EvidenceKey of(RagEvidence item) {
            return new EvidenceKey(
                    item.kbId(),
                    item.docId(),
                    item instanceof RagEvidence.Vector v ? v.hit().publishedParseVersion() : null,
                    item instanceof RagEvidence.Vector v
                                    && "feedback_interval".equals(v.hit().sourceType())
                            ? slot(v.hit())
                            : item.content());
        }
    }
}
