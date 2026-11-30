package com.documind.rag.retrieval;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.KbTermExpansionService;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.service.QueryTermNormalizer;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.rerank.ConfiguredReranker;
import com.documind.repository.rerank.JevDecisionClient;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** L3 连接已有能力，不另写一套向量 SQL，也不在模型调用外包数据库事务。 */
@Service
public class RagRetrievalService {
    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(RagRetrievalService.class);
    private static final int RRF_K = 60;
    private static final double SYNONYM_EXPANSION_WEIGHT = 0.85;
    private final KnowledgeBaseCatalog catalog;
    private final EmbeddingService embeddings;
    private final KnowledgeVectorSearchService search;
    private final RagChatProperties properties;
    private final Optional<GraphSearchChannel> graph;
    private final ConfiguredReranker reranker;
    private final Optional<JevDecisionClient> jevClient;
    private final Optional<QueryTermNormalizer> termNormalizer;
    private final Optional<KbTermExpansionService> termExpansion;

    public RagRetrievalService(
            KnowledgeBaseCatalog catalog,
            EmbeddingService embeddings,
            KnowledgeVectorSearchService search,
            RagChatProperties properties,
            Optional<GraphSearchChannel> graph,
            ConfiguredReranker reranker) {
        this(
                catalog,
                embeddings,
                search,
                properties,
                graph,
                reranker,
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
    }

    public RagRetrievalService(
            KnowledgeBaseCatalog catalog,
            EmbeddingService embeddings,
            KnowledgeVectorSearchService search,
            RagChatProperties properties,
            Optional<GraphSearchChannel> graph,
            ConfiguredReranker reranker,
            Optional<JevDecisionClient> jevClient) {
        this(
                catalog,
                embeddings,
                search,
                properties,
                graph,
                reranker,
                jevClient,
                Optional.empty(),
                Optional.empty());
    }

    @Autowired
    public RagRetrievalService(
            KnowledgeBaseCatalog catalog,
            EmbeddingService embeddings,
            KnowledgeVectorSearchService search,
            RagChatProperties properties,
            Optional<GraphSearchChannel> graph,
            ConfiguredReranker reranker,
            Optional<JevDecisionClient> jevClient,
            Optional<QueryTermNormalizer> termNormalizer,
            Optional<KbTermExpansionService> termExpansion) {
        this.catalog = catalog;
        this.embeddings = embeddings;
        this.search = search;
        this.properties = properties;
        this.graph = graph;
        this.reranker = reranker;
        this.jevClient = jevClient;
        this.termNormalizer = termNormalizer;
        this.termExpansion = termExpansion;
    }

    private record ScoredEvidence(RagEvidence evidence, double score) {}

    private record EmbeddingKey(String model, String question) {}

    private List<RagEvidence> candidates(
            KnowledgeBaseCatalog.Scope scope,
            List<String> questions,
            int topK,
            BooleanSupplier cancelled,
            Map<EmbeddingKey, float[]> queryVectors) {
        var bestVector = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        var bestKeyword = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        var bestWikiSource = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        var bestEntity = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        var bestGraph = new HashMap<EvidenceKey, RagEvidence.Graph>();
        for (String question : questions) {
            checkCancelled(cancelled);
            if (scope.vectorEnabled()) {
                var key = new EmbeddingKey(scope.embeddingModel(), question);
                float[] vector =
                        queryVectors.computeIfAbsent(
                                key,
                                input -> {
                                    var values = embeddings.embed(input.question(), input.model());
                                    float[] result = new float[values.size()];
                                    for (int i = 0; i < values.size(); i++)
                                        result[i] = values.get(i);
                                    return result;
                                });
                checkCancelled(cancelled);
                for (var hit : search.search(scope.collectionName(), vector, topK)) {
                    if (hit.distance() != null
                            && Double.isFinite(hit.distance())
                            && hit.distance() <= properties.getMaxDistance())
                        bestVector.merge(
                                hit.chunkId(), hit, (a, b) -> a.distance() <= b.distance() ? a : b);
                }
            }
            if (scope.keywordEnabled()) {
                Map<String, Double> extraTermWeights = collectLexicalExpansions(scope, question);
                var keywordHits =
                        extraTermWeights.isEmpty()
                                ? search.searchKeywords(scope.collectionName(), question, topK)
                                : search.searchKeywordsExpanded(
                                        scope.collectionName(), question, extraTermWeights, topK);
                for (var hit : keywordHits)
                    bestKeyword.merge(hit.chunkId(), hit, (a, b) -> a.score() >= b.score() ? a : b);
            }
            for (var hit : search.searchEntities(scope.collectionName(), question, topK))
                bestEntity.merge(hit.chunkId(), hit, (a, b) -> a.score() >= b.score() ? a : b);
            for (var hit : search.searchWikiSources(scope.collectionName(), question, topK))
                bestWikiSource.merge(hit.chunkId(), hit, (a, b) -> a.score() >= b.score() ? a : b);
            checkCancelled(cancelled);
            for (var hit :
                    graph.map(channel -> channel.search(scope, question)).orElseGet(List::of))
                bestGraph.merge(EvidenceKey.of(hit), hit, (a, b) -> a.score() >= b.score() ? a : b);
        }

        var vectors =
                bestVector.values().stream()
                        .sorted(
                                Comparator.comparingDouble(
                                                KnowledgeVectorSearchService.Hit::distance)
                                        .thenComparing(KnowledgeVectorSearchService.Hit::chunkId))
                        .<RagEvidence>map(RagEvidence.Vector::new)
                        .toList();
        var graphs =
                bestGraph.values().stream()
                        .sorted(
                                Comparator.comparingDouble(RagEvidence.Graph::score)
                                        .reversed()
                                        .thenComparing(RagEvidence.Graph::evidenceId))
                        .<RagEvidence>map(item -> item)
                        .toList();
        return fuseChannels(
                List.of(
                        vectors,
                        byScore(bestKeyword),
                        byScore(bestEntity),
                        byScore(bestWikiSource),
                        graphs),
                600);
    }

    private Map<String, Double> collectLexicalExpansions(
            KnowledgeBaseCatalog.Scope scope, String question) {
        var extra = new LinkedHashMap<String, Double>();
        if (properties.isSynonymExpansionEnabled() && termNormalizer.isPresent()) {
            try {
                for (String term : termNormalizer.get().expandBidirectional(question)) {
                    extra.merge(term, SYNONYM_EXPANSION_WEIGHT, Math::max);
                }
            } catch (RuntimeException failure) {
                log.debug("Bidirectional synonym expansion skipped: {}", failure.getMessage());
            }
        }
        if (properties.isTermVectorExpansionEnabled()
                && scope.vectorEnabled()
                && termExpansion.isPresent()) {
            try {
                var vectorTerms =
                        termExpansion
                                .get()
                                .expandQueryTerms(
                                        scope.collectionName(),
                                        scope.embeddingModel(),
                                        question,
                                        properties.getTermVectorMinSimilarity(),
                                        properties.getTermVectorMaxExpansions());
                if (vectorTerms != null) {
                    vectorTerms.forEach((term, weight) -> extra.merge(term, weight, Math::max));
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

    private List<ScoredEvidence> scoreAndRank(
            List<String> questions,
            List<RagEvidence> candidates,
            List<ScoredEvidence> previousEvidence,
            BooleanSupplier cancelled) {
        checkCancelled(cancelled);
        if (candidates.isEmpty()) return List.of();
        if (candidates.size() < 2) return List.of(new ScoredEvidence(candidates.get(0), 1.0));

        String combinedQuery = String.join("\n", questions);
        List<ConfiguredReranker.Rank> order = List.of();
        boolean usedJev = false;

        if (jevClient.isPresent() && jevClient.get().isEnabled()) {
            try {
                var jevCandidates =
                        candidates.stream()
                                .map(c -> new JevDecisionClient.Candidate(c.docName(), c.content()))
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
                                candidates.stream().map(RagEvidence::content).toList());
            } catch (RuntimeException error) {
                log.warn("Rerank 未完成，使用 RRF 候选排序");
            }
        }
        checkCancelled(cancelled);

        if (order.isEmpty()) {
            var fallback = new ArrayList<ScoredEvidence>(candidates.size());
            for (int i = 0; i < candidates.size(); i++) {
                fallback.add(new ScoredEvidence(candidates.get(i), 1.0 / (1.0 + i)));
            }
            return List.copyOf(fallback);
        }

        var result = new ArrayList<ScoredEvidence>(candidates.size());
        var seen = new HashSet<Integer>();
        for (var row : order) {
            if (row.index() >= 0 && row.index() < candidates.size() && seen.add(row.index())) {
                result.add(new ScoredEvidence(candidates.get(row.index()), row.score()));
            }
        }
        for (int i = 0; i < candidates.size(); i++) {
            if (seen.add(i)) {
                result.add(new ScoredEvidence(candidates.get(i), 0.0));
            }
        }
        return List.copyOf(result);
    }

    public record Target(String kbId, List<String> questions, int topK) {}

    public List<RagEvidence> retrieveRouted(
            List<Target> targets, BooleanSupplier cancelled) {
        if (targets.isEmpty() || targets.size() > 6) throw new ClientException("检索范围不合法");
        var scopes = new LinkedHashMap<String, KnowledgeBaseCatalog.Scope>();
        for (var target : targets) {
            if (target.questions().isEmpty()
                    || target.questions().size() > properties.getMaxSearchQuestions())
                throw new ClientException("检索问题数量不合法");
            target.questions().forEach(this::validateQuestion);
            scopes.computeIfAbsent(target.kbId(), catalog::requireReady);
        }
        var queryVectors = new HashMap<EmbeddingKey, float[]>();
        var questions = new LinkedHashSet<String>();
        var channels = new ArrayList<List<RagEvidence>>();
        int resultLimit = properties.getTopK();
        for (var target : targets) {
            questions.addAll(target.questions());
            int limit = target.topK() <= 0 ? properties.getTopK() : Math.min(100, target.topK());
            if (targets.size() == 1) resultLimit = limit;
            channels.add(candidates(scopes.get(target.kbId()), target.questions(),
                    limit, cancelled, queryVectors));
        }
        var questionList = List.copyOf(questions);
        var fused = fuseChannels(channels, 600);
        var scored = scoreAndRank(questionList, fused, List.of(), cancelled);
        scored = runMultihopExpansion(scopes, questionList, fused, scored, cancelled);

        var ranked = scored.stream().map(ScoredEvidence::evidence).toList();
        if (properties.isDppDiversityEnabled()) {
            ranked = LocalDppReranker.rank(ranked, RagEvidence::content, resultLimit);
        }
        var finalists = ranked.stream().limit(resultLimit).toList();
        return expand(scopes, finalists, cancelled).stream()
                .filter(item -> item.content() != null && !item.content().isBlank()).toList();
    }

    private List<ScoredEvidence> runMultihopExpansion(
            Map<String, KnowledgeBaseCatalog.Scope> scopes,
            List<String> questions,
            List<RagEvidence> initialFused,
            List<ScoredEvidence> currentScored,
            BooleanSupplier cancelled) {
        int maxHops = Math.min(2, properties.getMultihopMaxHops());
        if (!properties.isMultihopExpansionEnabled() || maxHops <= 0 || currentScored.isEmpty()) {
            return currentScored;
        }
        String primaryQuestion = String.join(" ", questions);
        var protectedHits =
                currentScored.subList(0, Math.min(5, currentScored.size())).stream()
                        .map(ScoredEvidence::evidence)
                        .toList();
        var seenChunkIds = new HashSet<String>();
        for (var item : initialFused) {
            if (item instanceof RagEvidence.Vector v) {
                seenChunkIds.add(v.hit().chunkId());
            }
        }
        var expandedSeedIds = new HashSet<String>();
        var carried = new LinkedHashMap<EvidenceKey, RagEvidence>();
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
                    carried.putIfAbsent(EvidenceKey.of(v), v);
                    picked++;
                }
            }
            if (seedsByKb.isEmpty()) break;

            var newHits = new ArrayList<RagEvidence>();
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
                                properties.getMultihopCandidateLimit());
                if (expanded == null) continue;
                for (var hit : expanded) {
                    if (seenChunkIds.add(hit.chunkId())) {
                        newHits.add(new RagEvidence.Vector(hit));
                    }
                }
            }
            if (newHits.isEmpty()) break;

            var poolMap = new LinkedHashMap<EvidenceKey, RagEvidence>();
            for (var item : protectedHits) poolMap.putIfAbsent(EvidenceKey.of(item), item);
            for (var item : carried.values()) poolMap.putIfAbsent(EvidenceKey.of(item), item);
            for (var item : scored) {
                if (poolMap.size() >= 20) break;
                poolMap.putIfAbsent(EvidenceKey.of(item.evidence()), item.evidence());
            }
            for (var item : newHits) poolMap.putIfAbsent(EvidenceKey.of(item), item);

            var contextEvidence = scored.subList(0, Math.min(10, scored.size()));
            scored = scoreAndRank(questions, List.copyOf(poolMap.values()), contextEvidence, cancelled);
        }
        return scored;
    }

    private List<RagEvidence> expand(
            Map<String, KnowledgeBaseCatalog.Scope> scopes, List<RagEvidence> finalists,
            BooleanSupplier cancelled) {
        var seedsByKb = new LinkedHashMap<String, List<KnowledgeVectorSearchService.Hit>>();
        for (var item : finalists)
            if (item instanceof RagEvidence.Vector vector)
                seedsByKb.computeIfAbsent(item.kbId(), id -> new ArrayList<>()).add(vector.hit());

        var expandedBySeed = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        for (var entry : seedsByKb.entrySet()) {
            checkCancelled(cancelled);
            String collection = scopes.get(entry.getKey()).collectionName();
            for (var hit : search.expand(collection, entry.getValue()))
                for (String id : hit.matchedChunkIds()) expandedBySeed.put(id, hit);
        }

        var output = new ArrayList<RagEvidence>();
        var emitted = new HashSet<String>();
        for (var item : finalists) {
            if (item instanceof RagEvidence.Vector seed) {
                var hit = expandedBySeed.get(seed.hit().chunkId());
                if (hit != null && emitted.add(hit.chunkId())) output.add(new RagEvidence.Vector(hit));
            } else {
                output.add(item);
            }
        }
        return output;
    }

    private void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) throw new CancellationException("任务已结束");
    }

    /** RRF 合并通道名次，保留原始分数。 */
    private List<RagEvidence> fuseChannels(List<List<RagEvidence>> channels, int topK) {
        var candidates = new LinkedHashMap<EvidenceKey, RagEvidence>();
        var scores = new HashMap<EvidenceKey, Double>();
        for (var channel : channels) {
            var seen = new HashSet<EvidenceKey>();
            for (int i = 0; i < channel.size(); i++) {
                var item = channel.get(i);
                var key = EvidenceKey.of(item);
                if (!seen.add(key)) continue; // 同一路的重复正文不能额外投票。
                // 仅同库同文档且正文完全一致才合并；先放向量，保留真实业务块及原 distance。
                candidates.putIfAbsent(key, item);
                scores.merge(key, 1.0 / (RRF_K + i + 1), Double::sum);
            }
        }
        var ranked = new ArrayList<>(candidates.entrySet());
        // List.sort 稳定，等分沿用通道及原名次的确定顺序。
        ranked.sort(
                Comparator.comparingDouble(
                                (Map.Entry<EvidenceKey, RagEvidence> entry) ->
                                        scores.get(entry.getKey()))
                        .reversed());
        return ranked.stream().limit(topK).map(Map.Entry::getValue).toList();
    }

    private void validateQuestion(String question) {
        if (question == null
                || question.isBlank()
                || question.codePointCount(0, question.length()) > 2000)
            throw new ClientException("问题不能为空且不能超过 2000 字符");
    }

    private record EvidenceKey(String kbId, String docId, String content) {
        static EvidenceKey of(RagEvidence item) {
            return new EvidenceKey(item.kbId(), item.docId(), item.content());
        }
    }
}
