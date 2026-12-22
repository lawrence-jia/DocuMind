package com.documind.rag.retrieval;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.kb.service.RetrievalPatchService;
import com.documind.kb.service.RetrievalPatchService.Kind;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.EvidenceBuilder;
import com.documind.rag.prompt.QueryFocus;
import com.documind.rag.service.QueryTermNormalizer;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.rerank.ConfiguredReranker;
import com.documind.repository.rerank.JevDecisionClient;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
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
import java.util.concurrent.Executor;
import org.springframework.beans.factory.annotation.Qualifier;
import com.documind.repository.rerank.ResourceLimiter;
import java.util.function.BooleanSupplier;

/** L3 连接已有能力，不另写一套向量 SQL，也不在模型调用外包数据库事务。 */
@Service
public class RagRetrievalService {
    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(RagRetrievalService.class);
    private static final double RERANK_DEGRADE_FLOOR = 0.30;
    private static final double RERANK_DEGRADE_FACTOR = 0.70;
    private static final double SYNONYM_EXPANSION_WEIGHT = 0.60;
    private static final int AGENT_RERANK_DOCS = 36;
    private static final int AGENT_RERANK_CHARS = 108_000;
    private static final long AGENT_RERANK_NANOS = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(5000);

    private final KnowledgeBaseCatalog catalog;
    private final EmbeddingService embeddings;
    private final KnowledgeVectorSearchService search;
    private final RagChatProperties properties;
    private final ConfiguredReranker reranker;
    private final Optional<JevDecisionClient> jevClient;
    private final RetrievalPatchService feedback;
    private final Optional<QueryTermNormalizer> termNormalizer;

    public RagRetrievalService(KnowledgeBaseCatalog catalog, EmbeddingService embeddings,
            KnowledgeVectorSearchService search, RagChatProperties properties, ConfiguredReranker reranker) {
        this(catalog, embeddings, search, properties, reranker, Optional.empty(), null, Optional.empty());
    }

    public RagRetrievalService(KnowledgeBaseCatalog catalog, EmbeddingService embeddings,
            KnowledgeVectorSearchService search, RagChatProperties properties, ConfiguredReranker reranker,
            RetrievalPatchService feedback) {
        this(catalog, embeddings, search, properties, reranker, Optional.empty(), feedback, Optional.empty());
    }

    public RagRetrievalService(KnowledgeBaseCatalog catalog, EmbeddingService embeddings,
            KnowledgeVectorSearchService search, RagChatProperties properties, ConfiguredReranker reranker,
            Optional<JevDecisionClient> jev, RetrievalPatchService feedback, Optional<QueryTermNormalizer> terms) {
        this(catalog, embeddings, search, properties, reranker, jev, feedback, terms,
                new ResourceLimiter(6, 4, 4, 4, 8, 1500, false), Runnable::run);
    }

    @Autowired
    public RagRetrievalService(KnowledgeBaseCatalog catalog, EmbeddingService embeddings,
            KnowledgeVectorSearchService search, RagChatProperties properties, ConfiguredReranker reranker,
            Optional<JevDecisionClient> jevClient, RetrievalPatchService feedback, Optional<QueryTermNormalizer> termNormalizer,
            ResourceLimiter limits, @Qualifier("ragRecallExecutor") Executor recallExecutor) {
        this.limits = limits;
        this.recallExecutor = recallExecutor;
        this.catalog = catalog;
        this.embeddings = embeddings;
        this.search = search;
        this.properties = properties;
        this.reranker = reranker;
        this.jevClient = jevClient;
        this.feedback = feedback;
        this.termNormalizer = termNormalizer;
    }

    private final ResourceLimiter limits;
    private final Executor recallExecutor;

    private record WeightedChannel(List<RagEvidence> items, double weight) {}

    private record ScoredEvidence(RagEvidence evidence, double score, double modelScore) {}

    private record Ranking(List<ScoredEvidence> items, boolean modelScored, boolean jevScored) {
        Ranking(List<ScoredEvidence> items, boolean modelScored) {
            this(items, modelScored, false);
        }
    }

    private record RetrievalPass(List<RagEvidence> selected, boolean retry) {}

    private List<ScoredEvidence> candidates(
            KnowledgeBaseCatalog.Scope scope,
            List<String> questions,
            int recallTopK,
            BooleanSupplier cancelled,
            ParallelRecall recall,
            List<Kind> kinds,
            String draft,
            RetrievalDiagnostics diagnostics,
            OffsetDateTime asOf, boolean quick, boolean semanticOnly) {
        var channels = recall.fetch(scope, questions, recallTopK,
                q -> collectLexicalExpansions(scope, q), quick, semanticOnly);
        if (diagnostics != null && recall.degraded()) diagnostics.degraded();
        var perQuery = new ArrayList<List<ScoredEvidence>>();
        for (int i = 0; i < questions.size(); i++) {
            checkCancelled(cancelled);
            perQuery.add(fuseQuery(scope, questions.get(i), recallTopK, cancelled, channels.get(i),
                    kinds, draft, diagnostics, asOf, quick, semanticOnly));
        }
        return perQuery.size() == 1 ? perQuery.get(0) : interleaveUnique(perQuery, 600);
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

    private List<ScoredEvidence> fuseQuery(
            KnowledgeBaseCatalog.Scope scope, String question, int recallTopK,
            BooleanSupplier cancelled, ParallelRecall.Channels channelsForQuery, List<Kind> kinds,
            String draft, RetrievalDiagnostics diagnostics, OffsetDateTime asOf, boolean quick, boolean semanticOnly) {
        var bestVector = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        var bestKeyword = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        var bestEntity = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        for (var hit : channelsForQuery.dense()) {
            if (hit.distance() != null && Double.isFinite(hit.distance()) && hit.distance() <= properties.getMaxDistance())
                bestVector.merge(hit.chunkId(), hit, (a, b) -> a.distance() <= b.distance() ? a : b);
        }
        if (!semanticOnly) {
            for (var hit : channelsForQuery.keyword())
                bestKeyword.merge(hit.chunkId(), hit, (a, b) -> score(a) >= score(b) ? a : b);
            for (var hit : channelsForQuery.entity())
                bestEntity.merge(hit.chunkId(), hit, (a, b) -> score(a) >= score(b) ? a : b);

            if (!quick && scope.keywordEnabled() && properties.isQueryExpansionEnabled() && bestKeyword.size() < properties.getTopK()) {
                int depth = Math.min(200, Math.max(recallTopK, properties.getTopK()) * 2);
                var variants = new HashSet<String>();
                for (String variant : WeKnoraQueryExpander.expand(question)) {
                    if (!variants.add(variant.toLowerCase(java.util.Locale.ROOT))) continue;
                    checkCancelled(cancelled);
                    var hits = limits.database.call(() -> search.searchKeywords(scope.collectionName(), variant, depth, asOf));
                    for (var hit : hits) bestKeyword.merge(hit.chunkId(), hit, (a, b) -> score(a) >= score(b) ? a : b);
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
            diagnostics.compare(vectors, channels.get(1).items());
            diagnostics.record(scope.id() + "/vector", vectors);
            diagnostics.record(scope.id() + "/keyword", channels.get(1).items());
            if (!quick) diagnostics.record(scope.id() + "/entity", channels.get(2).items());
        }
        if (scope.keywordEnabled() && !kinds.isEmpty()) {
            var best = new LinkedHashMap<String, KnowledgeVectorSearchService.Hit>();
            checkCancelled(cancelled);
            for (var hit : limits.database.call(() -> feedback.search(scope.id(), question, kinds, draft, recallTopK, asOf))) {
                best.merge(slot(hit), hit, (a, b) -> score(a) >= score(b) ? a : b);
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
        if (channelsForQuery.vector() != null && kinds.contains(Kind.interval)) {
            var intervals = new LinkedHashMap<String, KnowledgeVectorSearchService.Hit>();
            checkCancelled(cancelled);
            float[] vector = channelsForQuery.vector();
            for (var hit : limits.database.call(() -> feedback.searchIntervals(scope.id(), scope.embeddingModel(), vector,
                    properties.getMaxDistance(), draft, recallTopK, asOf))) {
                intervals.merge(slot(hit), hit, (a, b) -> score(a) >= score(b) ? a : b);
            }
            var hits = byScore(intervals).stream().limit(recallTopK).toList();
            if (diagnostics != null) diagnostics.record(scope.id() + "/intervalVector", hits);
            channels.add(new WeightedChannel(hits, properties.getRrfVectorWeight()));
        }
        return fuseWeightedChannels(channels, 600);
    }

    Map<String, Double> collectLexicalExpansions(
            KnowledgeBaseCatalog.Scope scope, String question) {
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
        return extra;
    }

    private static double score(KnowledgeVectorSearchService.Hit hit) {
        return hit.score() == null ? 0 : hit.score();
    }

    private List<RagEvidence> byScore(Map<String, KnowledgeVectorSearchService.Hit> hits) {
        return hits.values().stream()
                .sorted(
                        Comparator.comparingDouble(
                                        RagRetrievalService::score)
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
        return scoreAndRank(questions, candidates, previousEvidence, resultLimit, cancelled, false, false, false);
    }

    private Ranking scoreAndRank(
            List<String> questions,
            List<ScoredEvidence> candidates,
            List<ScoredEvidence> previousEvidence,
            int resultLimit,
            BooleanSupplier cancelled,
            boolean excludePrior, boolean skipJev, boolean semanticOnly) {
        checkCancelled(cancelled);
        if (candidates.isEmpty()) return new Ranking(List.of(), false);
        boolean isFollowUp = previousEvidence != null && !previousEvidence.isEmpty();
        List<ScoredEvidence> filteredCandidates = candidates;
        if (isFollowUp && excludePrior) {
            var priorKeys = new HashSet<EvidenceKey>(previousEvidence.size());
            var seeds = new HashSet<String>();
            for (var prior : previousEvidence) {
                priorKeys.add(EvidenceKey.of(prior.evidence()));
                var hit = ((RagEvidence.Vector) prior.evidence()).hit();
                if (!isFeedback(hit)) hit.matchedChunkIds().forEach(id -> seeds.add(seedSlot(hit, id)));
            }
            var fresh = new ArrayList<ScoredEvidence>(candidates.size());
            for (var candidate : candidates) {
                if (!priorKeys.contains(EvidenceKey.of(candidate.evidence()))
                        && !seeds.contains(identity(candidate.evidence()))) {
                    fresh.add(candidate);
                }
            }
            filteredCandidates = fresh;
        }
        int rerankCap = isFollowUp ? properties.getFollowUpMaxRerankCandidates() : properties.getMaxRerankCandidates();
        int cap = Math.min(filteredCandidates.size(), Math.max(rerankCap, resultLimit));
        List<ScoredEvidence> pool = filteredCandidates.subList(0, cap);

        if (pool.size() < 2) {
            return new Ranking(pool, false);
        }

        String combinedQuery = String.join("\n", questions);
        // Only searchFresh uses this path. Preserve the leading RRF hits, then reserve space for
        // identifiers and entity phrases that the vector channel may have ranked much lower.
        var local = skipJev && !semanticOnly ? lexicalFallback(combinedQuery, pool) : pool;
        var remote = skipJev ? agentCandidates(combinedQuery, pool, local, resultLimit) : pool;
        List<ConfiguredReranker.Rank> order = List.of();
        boolean usedJev = false;

        if (!skipJev && jevClient.isPresent() && jevClient.get().isEnabled()) {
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
                        previousEvidence.stream().limit(5)
                                .map(
                                        e ->
                                                new JevDecisionClient.Evidence(
                                                        e.evidence().docName(),
                                                        e.evidence().content(),
                                                        e.score()))
                                .toList();
                order = jevClient.get().scoreWithContext(combinedQuery, jevCandidates, jevContext);
                usedJev = !order.isEmpty();
            } catch (CancellationException cancelledCall) { throw cancelledCall; }
            catch (RuntimeException error) {
                log.warn("JEV 上下文判别未完成，回退至常规 Rerank: {}", error.getMessage());
            }
        }

        if (!usedJev) {
            try {
                if (skipJev) {
                    long deadline = System.nanoTime() + AGENT_RERANK_NANOS;
                    var texts = remote.stream().map(c -> agentPassage(combinedQuery, c.evidence(), remote.size())).toList();
                    order = limits.rerank.call(() -> reranker.rankForAgent(combinedQuery, texts, deadline));
                } else {
                    order = limits.rerank.call(() -> reranker.rank(combinedQuery,
                            pool.stream().map(c -> rerankPassage(c.evidence())).toList()));
                }
            } catch (CancellationException cancelledCall) { throw cancelledCall; }
            catch (RuntimeException error) {
                log.warn("Rerank 未完成，使用{}排序 ({})", skipJev ? "本地词项与 RRF" : "RRF",
                        error.getClass().getSimpleName());
            }
        }
        checkCancelled(cancelled);

        if (order.isEmpty()) {
            int preCollapseCap = Math.min(pool.size(), Math.max(resultLimit * 4, 20));
            return new Ranking(local.subList(0, preCollapseCap), false);
        }

        var valid =
                order.stream()
                        .filter(r -> r.index() >= 0 && r.index() < remote.size() && Double.isFinite(r.score()))
                        .toList();
        // JEV 判别式打分呈强两极分布，不能套用常规 Cross-Encoder 的 0.20 硬阈值过滤，否则会误杀二跳桥接句甚至导致 0 召回。
        var passing = usedJev ? valid : applyWeKnoraThreshold(valid, skipJev ? Math.min(resultLimit, 5) : 0);
        if (skipJev && passing.size() < Math.min(3, resultLimit)) {
            passing = retainExactBridge(combinedQuery, remote, valid, passing);
        }
        if (skipJev && semanticOnly && passing.isEmpty()) {
            passing = nearestSemanticHit(remote, valid);
        }
        if (passing.isEmpty()) {
            return new Ranking(List.of(), true, usedJev);
        }

        boolean crossHop = previousEvidence != null && !previousEvidence.isEmpty();
        var blended = new ArrayList<ScoredEvidence>(passing.size());
        var seenIdx = new HashSet<Integer>();
        for (var row : passing) {
            if (!seenIdx.add(row.index())) continue;
            var base = remote.get(row.index());
            double finalScore =
                    usedJev || crossHop ? row.score() : compositeScore(row.score(), base.score());
            blended.add(new ScoredEvidence(base.evidence(), finalScore, row.score()));
        }
        // JEV 只返回部分候选时，补齐剩余候选（模型分记 0.0）确保 Top-K 预算不被截断
        if (usedJev && blended.size() < resultLimit) {
            for (int i = 0; i < pool.size(); i++) {
                if (seenIdx.add(i)) {
                    var base = pool.get(i);
                    double finalScore = 0.0;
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

    /** Preserve one close paraphrase only on an empty agent semantic hop. Never promote a lexical
     * or expanded hit, synthesize a score, or bypass the normal publication and visibility checks. */
    private List<ConfiguredReranker.Rank> nearestSemanticHit(
            List<ScoredEvidence> remote, List<ConfiguredReranker.Rank> ranked) {
        double maxDistance = Math.min(properties.getMaxDistance(), properties.getAgentSemanticFallbackMaxDistance());
        if (maxDistance <= 0) return List.of();
        ConfiguredReranker.Rank nearest = null;
        for (var row : ranked) {
            if (!(remote.get(row.index()).evidence() instanceof RagEvidence.Vector v)
                    || !"vector".equals(v.hit().sourceType())) continue;
            Double distance = v.hit().distance();
            if (distance == null || !Double.isFinite(distance) || distance < 0 || distance > maxDistance) continue;
            if (nearest == null || distance < maxDistance) {
                nearest = row;
                maxDistance = distance;
            }
        }
        return nearest == null ? List.of() : List.of(nearest);
    }

    /** Keep at most one exact entity hit that global relevance thresholding would discard on a sparse hop. */
    private static List<ConfiguredReranker.Rank> retainExactBridge(
            String query, List<ScoredEvidence> remote, List<ConfiguredReranker.Rank> ranked,
            List<ConfiguredReranker.Rank> passing) {
        var missing = QueryFocus.anchors(query);
        if (missing.isEmpty()) return passing;
        for (var row : passing) {
            missing.removeAll(QueryFocus.anchors(remote.get(row.index()).evidence().content()));
        }
        if (missing.isEmpty()) return passing;
        for (var row : ranked) {
            if (passing.contains(row)) continue;
            String body = remote.get(row.index()).evidence().content();
            if (!Collections.disjoint(missing, QueryFocus.anchors(body))) {
                var kept = new ArrayList<>(passing);
                kept.add(row);
                return kept;
            }
        }
        return passing;
    }

    private static List<ScoredEvidence> lexicalFallback(String query, List<ScoredEvidence> pool) {
        var focus = new QueryFocus(query);
        return pool.stream().map(item -> {
            double coverage = focus.coverage(item.evidence().content());
            // Fused scores are normalized within this lookup. Local coverage is never a model score.
            return new ScoredEvidence(item.evidence(), 0.70 * item.score() + 0.30 * coverage, 0);
        }).sorted(Comparator.comparingDouble(ScoredEvidence::score).reversed()).toList();
    }

    private static List<ScoredEvidence> agentCandidates(String query, List<ScoredEvidence> pool,
                                                         List<ScoredEvidence> local, int limit) {
        int cap = Math.max(AGENT_RERANK_DOCS, limit);
        if (pool.size() <= cap) return pool;
        var selected = new LinkedHashMap<String, ScoredEvidence>();
        for (var item : pool.subList(0, cap / 2)) selected.put(identity(item.evidence()), item);
        // Reserve six of the remaining slots for names and conditions missing from the RRF head.
        var leading = java.util.stream.IntStream.range(0, cap / 2).boxed().toList();
        var bodies = pool.stream().map(item -> item.evidence().content()).toList();
        for (int i : new QueryFocus(query).complementary(bodies, leading, 6)) {
            var item = pool.get(i);
            selected.putIfAbsent(identity(item.evidence()), item);
        }
        var originals = new HashMap<String, ScoredEvidence>();
        for (var item : pool) originals.put(identity(item.evidence()), item);
        for (var item : local) {
            String key = identity(item.evidence());
            selected.putIfAbsent(key, originals.get(key));
            if (selected.size() == cap) break;
        }
        return List.copyOf(selected.values());
    }

    private String agentPassage(String query, RagEvidence evidence, int count) {
        int configured = properties.getRerankMaxPassageChars();
        int cap = Math.min(configured > 0 ? configured : 7500, AGENT_RERANK_CHARS / count);
        String title = Objects.toString(evidence.docName(), "").strip();
        String body = Objects.toString(evidence.content(), "").strip();
        if (title.isBlank() || body.startsWith(title) || title.length() + 1 >= cap / 2)
            return EvidenceBuilder.extractRelevantSnippet(query, body, cap);
        return title + "\n" + EvidenceBuilder.extractRelevantSnippet(query, body, cap - title.length() - 1);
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
        return applyWeKnoraThreshold(scores, 0);
    }

    /**
     * When {@code cliffProtectCount > 0} (Agent multi-hop retrieval), keep up to that many passages
     * that already cleared {@code rerankThreshold} before applying relative top-1 cliff pruning,
     * so one strong hop-1 hit does not prune genuine hop-2/3 passages.
     */
    List<ConfiguredReranker.Rank> applyWeKnoraThreshold(
            List<ConfiguredReranker.Rank> scores, int cliffProtectCount) {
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
        int protectedSlots = Math.max(minKeep, cliffProtectCount);
        if (cliffRatio <= 0.0 || passing.size() <= protectedSlots) {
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
            if (i < protectedSlots || row.score() >= cliffFloor) {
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
        var session = open(cancelled, kinds, draft, diagnostics, evaluationAsOf);
        var selected = session.search(targets, false, null, List.of());
        if (diagnostics != null) diagnostics.record("selected", selected);
        session.resolve();
        return selected;
    }

    /** A bounded dense + lexical pass. No expansion, reranking or follow-up. */
    public List<RagEvidence> preview(List<String> kbIds, String query, int limit,
                                     BooleanSupplier cancelled, OffsetDateTime asOf) {
        int topK = Math.min(properties.getTopK(), limit);
        var targets = kbIds.stream().map(id -> new Target(id, List.of(query), topK)).toList();
        return open(cancelled, properties.getFeedbackKinds(), null, null, asOf)
                .search(targets, true, null, List.of()).stream().limit(topK).toList();
    }

    Session open(BooleanSupplier cancelled, List<Kind> kinds, String draft,
                 RetrievalDiagnostics diagnostics, OffsetDateTime evaluationAsOf) {
        return open(cancelled, kinds, draft, diagnostics, evaluationAsOf, false);
    }

    Session open(BooleanSupplier cancelled, List<Kind> kinds, String draft,
                 RetrievalDiagnostics diagnostics, OffsetDateTime evaluationAsOf, boolean skipJev) {
        return open(cancelled, kinds, draft, diagnostics, evaluationAsOf, skipJev, false);
    }

    Session open(BooleanSupplier cancelled, List<Kind> kinds, String draft,
                 RetrievalDiagnostics diagnostics, OffsetDateTime evaluationAsOf, boolean skipJev, boolean semanticOnly) {
        return new Session(cancelled, kinds, draft, diagnostics, skipJev, semanticOnly,
                evaluationAsOf == null ? OffsetDateTime.now(ZoneOffset.UTC) : evaluationAsOf);
    }

    /** Only the selected slots cross requests. Embeddings, database handles and recall caches stay local. */
    public record Selection(List<RagEvidence.Vector> hits, Map<String, Double> scores, List<String> bridges) {
        public static Selection unranked(List<RagEvidence.Vector> hits) {
            return new Selection(List.copyOf(hits), Map.of(), List.of());
        }
    }

    /** One question owns its scope snapshot, query vectors and scores. Never stored in the singleton. */
    final class Session {
        final BooleanSupplier cancelled;
        final List<Kind> kinds;
        final String draft;
        final RetrievalDiagnostics diagnostics;
        final boolean skipJev;
        final boolean semanticOnly;
        final OffsetDateTime asOf;
        final ParallelRecall recall;
        final Map<String, KnowledgeBaseCatalog.Scope> scopes = new LinkedHashMap<>();
        final Map<String, ScoredEvidence> scores = new LinkedHashMap<>();
        final Set<String> bridges = new LinkedHashSet<>();
        private final Set<String> shownSlots = new HashSet<>();
        private List<RagEvidence> prior = List.of();

        void excludeShown(List<RagEvidence.Vector> shown) {
            for (var vector : shown) {
                shownSlots.add(identity(vector));
                var hit = vector.hit();
                if (!isFeedback(hit)) hit.matchedChunkIds().forEach(id -> shownSlots.add(seedSlot(hit, id)));
            }
        }

        Session(BooleanSupplier cancelled, List<Kind> kinds, String draft,
                RetrievalDiagnostics diagnostics, boolean skipJev, boolean semanticOnly, OffsetDateTime asOf) {
            this.cancelled = cancelled;
            this.kinds = kinds;
            this.draft = draft;
            this.diagnostics = diagnostics;
            this.skipJev = skipJev;
            this.semanticOnly = semanticOnly;
            this.asOf = asOf;
            this.recall = new ParallelRecall(embeddings, search, limits, recallExecutor, cancelled, asOf);
        }

        Selection selection(List<RagEvidence> items) {
            var selected = new LinkedHashMap<String, Double>();
            for (var item : items) {
                String id = identity(item);
                selected.put(id, scores.get(id).score());
            }
            return new Selection(items.stream().map(RagEvidence.Vector.class::cast).toList(),
                    selected, bridges.stream().filter(selected::containsKey).toList());
        }

        // A previous rank is context for the next query, never a score on the new candidates.
        List<RagEvidence> restore(List<String> allowed, Selection previous) {
            if (previous.hits().isEmpty()) return List.of();
            checkCancelled(cancelled);
            if (allowed.isEmpty() || allowed.size() > 6) throw new ClientException("检索范围不合法");
            for (String id : allowed) scopes.computeIfAbsent(id, catalog::requireReady);
            for (var item : previous.hits()) {
                if (!scopes.containsKey(item.kbId())) throw new ClientException("证据不在本轮知识库范围内");
                String id = identity(item);
                scores.put(id, new ScoredEvidence(item, previous.scores().getOrDefault(id, 0d), 0));
            }
            var valid = current(List.copyOf(previous.hits()));
            var ids = valid.stream().map(RagRetrievalService::identity).toList();
            previous.bridges().stream().filter(ids::contains).forEach(bridges::add);
            return valid;
        }

        List<RagEvidence> search(List<Target> targets, boolean quick, String gapContext, List<RagEvidence> evidence) {
            prior = gapContext == null ? List.of() : evidence;
            checkCancelled(cancelled);
            if (targets.isEmpty() || targets.size() > 6) throw new ClientException("检索范围不合法");
            boolean initial = scopes.isEmpty();
            for (var target : targets) {
                if (target.questions().isEmpty() || target.questions().size() > properties.getMaxSearchQuestions())
                    throw new ClientException("检索问题数量不合法");
                target.questions().forEach(RagRetrievalService.this::validateQuestion);
                if (initial) scopes.computeIfAbsent(target.kbId(), catalog::requireReady);
                else if (!scopes.containsKey(target.kbId())) throw new ClientException("不能扩大检索范围");
            }
            var pass = retrievePass(targets, this, quick, true, gapContext);
            if (pass.retry()) pass = retrievePass(targets, this, quick, false, gapContext);
            return pass.selected();
        }

        // A handle may refer to an earlier round. Read only known slots and check publication again.
        List<RagEvidence> current(List<RagEvidence> items) {
            var known = items.stream().map(e -> scores.get(identity(e))).filter(Objects::nonNull).distinct().toList();
            return retainCurrent(scopes, known, draft, asOf, cancelled).stream().map(ScoredEvidence::evidence).toList();
        }

        void resolve() {
            if (diagnostics == null || !diagnostics.capturing() || feedback == null) return;
            try {
                limits.database.call(() -> {
                    diagnostics.resolve(feedback);
                    return null;
                });
            }
            catch (CancellationException stopped) { throw stopped; }
            catch (RuntimeException error) { log.warn("无法读取诊断来源位置", error); }
        }
    }

    /** Validate previously selected hits again when a later tool runs on another instance. */
    public List<RagEvidence> revalidate(List<String> allowed, List<? extends RagEvidence> evidence,
                                        OffsetDateTime asOf, BooleanSupplier cancelled) {
        var scopes = new LinkedHashMap<String, KnowledgeBaseCatalog.Scope>();
        var ranked = new ArrayList<ScoredEvidence>();
        for (var item : evidence) {
            checkCancelled(cancelled);
            if (!allowed.contains(item.kbId())) throw new ClientException("证据不在本轮知识库范围内");
            scopes.computeIfAbsent(item.kbId(), catalog::requireReady);
            ranked.add(new ScoredEvidence(item, 0, 0));
        }
        return retainCurrent(scopes, ranked, null, asOf, cancelled).stream().map(ScoredEvidence::evidence).toList();
    }

    public static String identity(RagEvidence item) {
        return slot(((RagEvidence.Vector) item).hit());
    }

    private RetrievalPass retrievePass(List<Target> targets, Session session, boolean quick,
                                       boolean allowRetry, String gapContext) {
        var scopes = session.scopes;
        var cancelled = session.cancelled;
        var diagnostics = session.diagnostics;
        var asOf = session.asOf;
        var questions = new LinkedHashSet<String>();
        var channels = new ArrayList<List<RagEvidence>>();
        List<ScoredEvidence> singleKbResult = List.of();
        int resultLimit = properties.getTopK();
        for (var target : targets) {
            questions.addAll(target.questions());
            int limit = target.topK() <= 0 ? properties.getTopK() : Math.min(100, target.topK());
            if (targets.size() == 1) resultLimit = limit;
            int recallDepth = Math.min(200, Math.max(limit, properties.getEmbeddingTopK()));
            if (quick) recallDepth = Math.min(recallDepth, 10);
            var perKb =
                    candidates(
                            scopes.get(target.kbId()),
                            target.questions(),
                            recallDepth,
                            cancelled,
                            session.recall,
                            session.kinds,
                            session.draft,
                            diagnostics, asOf, quick, session.semanticOnly);
            if (targets.size() == 1) {
                singleKbResult = perKb;
            } else {
                channels.add(perKb.stream().map(ScoredEvidence::evidence).toList());
            }
        }
        var questionList = List.copyOf(questions);
        var rankQuestions = new ArrayList<String>(questionList.size() + 1);
        // Only prepend gapContext (the original multi-hop question) when JEV contextual scoring is active.
        // Cross-encoder rerankers degrade sharply when a 4-hop question is prepended to a focused entity lookup.
        if (gapContext != null && !gapContext.isBlank() && !session.skipJev
                && jevClient.isPresent() && jevClient.get().isEnabled()) {
            rankQuestions.add(gapContext.strip());
        }
        rankQuestions.addAll(questionList);
        var priorScored = session.prior.stream()
                .map(e -> session.scores.get(identity(e))).toList();
        var fused = targets.size() == 1 ? singleKbResult : fuseChannels(channels, 600);
        if (diagnostics != null) fused = fused.subList(0, diagnostics.admitted(fused.size()));
        if (!quick && gapContext == null) {
            fused = expandCandidatesBeforeRerank(scopes, questionList, fused, cancelled, asOf);
        }
        if (!session.shownSlots.isEmpty()) {
            // Do this before thresholding: the strong first hop would otherwise hide weaker bridge hits.
            fused = fused.stream().filter(item -> !session.shownSlots.contains(identity(item.evidence()))).toList();
        }
        var initialRanking = quick ? new Ranking(fused.stream().limit(resultLimit).toList(), false)
                : scoreAndRank(rankQuestions, fused, priorScored, resultLimit, cancelled, !priorScored.isEmpty(),
                        session.skipJev, session.semanticOnly);
        // Agent hops are issued by Keel with a focused subquery and their own tool budget.
        boolean skipInternalMultihop = quick || session.skipJev || gapContext != null
                || shouldSkipMultihop(questionList, initialRanking);
        var scored =
                skipInternalMultihop
                        ? initialRanking.items()
                        : runMultihopExpansion(
                                scopes,
                                questionList,
                                fused,
                                initialRanking.items(),
                                resultLimit,
                                cancelled, asOf);
        var collapsed = expandAndCollapseParentSlots(scopes, scored, cancelled, asOf);
        if (diagnostics != null) {
            diagnostics.ranking(initialRanking.jevScored() ? "JEV" : initialRanking.modelScored() ? "RERANK" : "RRF");
            diagnostics.record(
                    "fused", fused.stream().map(ScoredEvidence::evidence).toList());
            diagnostics.record("reranked", scored.stream().map(ScoredEvidence::evidence).toList());
            diagnostics.record(
                    "collapsed", collapsed.stream().map(ScoredEvidence::evidence).toList());
        }
        // Do not expand an already expanded parent a second time or give all previous hits a perfect score.
        var combined = new LinkedHashMap<String, ScoredEvidence>();
        for (var item : priorScored) combined.put(identity(item.evidence()), item);
        for (var item : collapsed) combined.putIfAbsent(identity(item.evidence()), item);
        var current = retainCurrent(scopes, List.copyOf(combined.values()), session.draft, asOf, cancelled);
        if (allowRetry && current.size() < resultLimit
                && hasPublicationDrift(scopes, scored, current, asOf, cancelled))
            return new RetrievalPass(List.of(), true);
        var selected = selectRound(session, current, priorScored, initialRanking, resultLimit);
        return new RetrievalPass(selected, false);
    }

    /** Rank each query separately. A score on a gap is not comparable to one on the original question. */
    private List<RagEvidence> selectRound(Session session, List<ScoredEvidence> current, List<ScoredEvidence> prior,
                                          Ranking ranking, int limit) {
        var previous = new HashSet<String>();
        prior.forEach(item -> previous.add(identity(item.evidence())));
        var fresh = current.stream().filter(item -> !previous.contains(identity(item.evidence()))).toList();
        int cap = prior.isEmpty() ? limit : Math.min(limit, properties.getFollowUpTopK());
        var additions = selectFinalTopK(fresh, cap, !ranking.jevScored());
        var valid = new LinkedHashMap<String, ScoredEvidence>();
        current.forEach(item -> valid.put(identity(item.evidence()), item));

        var merged = new LinkedHashMap<String, RagEvidence>();
        if (!additions.isEmpty()) merged.put(identity(additions.get(0)), additions.get(0));
        session.bridges.stream().filter(previous::contains).filter(valid::containsKey).limit(5)
                .forEach(id -> merged.putIfAbsent(id, valid.get(id).evidence()));
        var retained = prior.stream().map(ScoredEvidence::evidence)
                .filter(e -> valid.containsKey(identity(e))).toList();
        for (int i = 0; i < Math.max(retained.size(), additions.size()); i++) {
            if (i < retained.size()) merged.putIfAbsent(identity(retained.get(i)), retained.get(i));
            if (i + 1 < additions.size()) merged.putIfAbsent(identity(additions.get(i+1)), additions.get(i+1));
        }
        var selected = merged.values().stream().limit(limit).toList();
        for (var item : selected) session.scores.put(identity(item), valid.get(identity(item)));
        if (ranking.modelScored()) selected.stream().map(RagRetrievalService::identity)
                .filter(id -> !previous.contains(id) && valid.get(id).modelScore() >= .55)
                .findFirst().ifPresent(session.bridges::add);
        return selected;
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
            if (limits.database.call(() -> search.hasPublishedVersionDrift(scope.collectionName(), entry.getValue(), asOf))) return true;
        }
        return false;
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
            var expanded = limits.database.call(() -> search.expandByTerms(
                    scope.collectionName(),
                    primaryQuestion,
                    entry.getValue(),
                    seenChunkIds,
                    properties.getPreRerankTermLimit(),
                    candidateCap,
                    asOf));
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
        if (!properties.isMultihopExpansionEnabled()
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
                        limits.database.call(() -> search.expandByTerms(
                                scope.collectionName(),
                                primaryQuestion,
                                entry.getValue(),
                                seenChunkIds,
                                properties.getMultihopTermLimit(),
                                properties.getMultihopCandidateLimit(), asOf));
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
                            cancelled, false, false, false);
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
            for (var hit : limits.database.call(() -> search.expand(collection, entry.getValue(), asOf)))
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
            currentPatches.put(kb, limits.database.call(() -> feedback.validIds(kb, ids, draft, asOf)));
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
            currentHits.addAll(limits.database.call(() -> search.retainCurrent(scopes.get(kb).collectionName(), hits, asOf)));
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
