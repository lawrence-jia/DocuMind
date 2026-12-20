package com.documind.kb.service.impl;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.repository.vector.config.RagVectorProperties;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * pgvector 检索的业务过滤：向量保留不等于允许返回，业务表是启停状态的唯一来源。
 *
 * <p>时间窗内向量较少时先按治理投影缩小范围，再精确排序。范围较大时先取有序 ANN 候选；在 pgvector 0.8+ 只读事务中开启
 * {@code hnsw.iterative_scan=relaxed_order} 避免 {@code ef_search} 提前截断。两条路径均关联业务表校验启停状态、发布时间窗与祖先约束。
 * 当结果不足 {@code topK} 且候选达到上限或存在暂存向量时，回退到直接按业务表过滤的精确查询。
 * 查询遵循 PostgreSQL 语句快照；禁用提交后的新查询会过滤，已开始的查询不被追溯取消。
 */
@Service
@ConditionalOnProperty(name = "rag.vector.type", havingValue = "pg", matchIfMissing = true)
public class PgKnowledgeVectorSearchService implements KnowledgeVectorSearchService {
    private static final int EXACT_WINDOW_THRESHOLD = 8192;
    private static final int ANN_MIN_CANDIDATES = 80;
    private static final int ANN_CANDIDATE_MULTIPLIER = 4;
    private static final int ANN_MAX_CANDIDATES = 1000;
    private static final int MAX_EXPANSION_DF_TERMS = 24;
    private static final int MAX_SQL_KEYWORD_TERMS = 6;
    private static final long LARGE_CORPUS_PRUNE_THRESHOLD = 1000L;
    private static final double MAX_SQL_TERM_DF_RATIO = 0.10;
    private static final long LEXICAL_STATS_TTL_MS = 5 * 60 * 1000L;
    private static final int MAX_CACHED_TERMS_PER_COLLECTION = 8192;
    private static final java.util.concurrent.ExecutorService EXPANSION_EXECUTOR =
            java.util.concurrent.Executors.newFixedThreadPool(
                    4,
                    r -> {
                        Thread t = new Thread(r, "sag2-term-expand");
                        t.setDaemon(true);
                        return t;
                    });

    private final KnowledgeChunkMapper chunks;
    private final RagVectorProperties vectorProperties;
    private final TransactionTemplate readTransaction;
    private volatile Boolean iterativeScanSupported;
    private volatile Boolean bm25IndexAvailable;
    private final ConcurrentHashMap<String, LexicalStatsCache> lexicalStatsCaches =
            new ConcurrentHashMap<>();

    @TransactionalEventListener
    public void onGovernanceChanged(KnowledgeDocumentServiceImpl.DocumentGovernanceChanged event) {
        lexicalStatsCaches.remove(event.collectionName());
    }

    private static final class LexicalStatsCache {
        final long createdAtMs = System.currentTimeMillis();
        volatile Long totalDocs;
        final ConcurrentHashMap<String, Long> termDocCounts = new ConcurrentHashMap<>();

        boolean isExpired(long nowMs) {
            return nowMs - createdAtMs >= LEXICAL_STATS_TTL_MS;
        }
    }

    private LexicalStatsCache lexicalStatsCache(String collectionName) {
        long now = System.currentTimeMillis();
        return lexicalStatsCaches.compute(
                collectionName,
                (key, existing) ->
                        existing == null || existing.isExpired(now)
                                ? new LexicalStatsCache()
                                : existing);
    }

    private long getCachedTotalDocs(String collectionName) {
        LexicalStatsCache cache = lexicalStatsCache(collectionName);
        Long cached = cache.totalDocs;
        if (cached != null) {
            return cached;
        }
        long total = chunks.countEligibleKeywordChunks(collectionName);
        cache.totalDocs = total;
        return total;
    }

    private Map<String, Long> getCachedTermDocFrequencies(
            String collectionName, List<String> terms) {
        if (terms == null || terms.isEmpty()) {
            return Map.of();
        }
        LexicalStatsCache cache = lexicalStatsCache(collectionName);
        var result = new HashMap<String, Long>(terms.size());
        var missing = new ArrayList<String>();
        for (String term : terms) {
            if (term == null || term.isBlank()) {
                continue;
            }
            Long cached = cache.termDocCounts.get(term);
            if (cached != null) {
                result.put(term, cached);
            } else {
                missing.add(term);
            }
        }
        if (!missing.isEmpty()) {
            var dfRows = chunks.countKeywordTermDocs(collectionName, missing);
            var fetched = new HashMap<String, Long>(missing.size());
            if (dfRows != null) {
                for (var df : dfRows) {
                    if (df != null && df.term() != null) {
                        fetched.put(df.term(), df.docCount());
                    }
                }
            }
            boolean allowStore = cache.termDocCounts.size() < MAX_CACHED_TERMS_PER_COLLECTION;
            for (String term : missing) {
                long count = fetched.getOrDefault(term, 0L);
                result.put(term, count);
                if (allowStore) {
                    cache.termDocCounts.putIfAbsent(term, count);
                }
            }
        }
        return result;
    }

    @Autowired
    public PgKnowledgeVectorSearchService(
            KnowledgeChunkMapper chunks,
            RagVectorProperties vectorProperties,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider) {
        this(
                chunks,
                vectorProperties,
                readOnlyTemplate(
                        transactionManagerProvider == null
                                ? null
                                : transactionManagerProvider.getIfAvailable()));
    }

    public PgKnowledgeVectorSearchService(
            KnowledgeChunkMapper chunks, RagVectorProperties vectorProperties) {
        this(chunks, vectorProperties, (TransactionTemplate) null);
    }

    public PgKnowledgeVectorSearchService(
            KnowledgeChunkMapper chunks,
            RagVectorProperties vectorProperties,
            PlatformTransactionManager transactionManager) {
        this(chunks, vectorProperties, readOnlyTemplate(transactionManager));
    }

    private PgKnowledgeVectorSearchService(
            KnowledgeChunkMapper chunks,
            RagVectorProperties vectorProperties,
            TransactionTemplate readTransaction) {
        this.chunks = chunks;
        this.vectorProperties = vectorProperties;
        this.readTransaction = readTransaction;
    }

    private static TransactionTemplate readOnlyTemplate(
            PlatformTransactionManager transactionManager) {
        if (transactionManager == null) {
            return null;
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(true);
        return template;
    }

    private boolean isBm25IndexAvailable() {
        Boolean cached = bm25IndexAvailable;
        if (cached != null) {
            return cached;
        }
        try {
            boolean supported = chunks.hasBm25Index();
            bm25IndexAvailable = supported;
            return supported;
        } catch (RuntimeException ex) {
            bm25IndexAvailable = false;
            return false;
        }
    }

    @Override
    public List<Hit> searchKeywords(String collectionName, String question, int topK, OffsetDateTime asOf) {
        return searchKeywordsExpanded(collectionName, question, Map.of(), topK, asOf);
    }

    @Override
    public List<Hit> searchKeywordsExpanded(
            String collectionName,
            String question,
            Map<String, Double> extraTermWeights,
            int topK,
            OffsetDateTime asOf) {
        if (collectionName == null
                || collectionName.isBlank()
                || question == null
                || question.isBlank()
                || topK < 1
                || topK > 200) throw new ClientException("全文检索参数不合法");
        boolean hasExtra = extraTermWeights != null && !extraTermWeights.isEmpty();
        if (isBm25IndexAvailable()) {
            String kbId = chunks.findKeywordEnabledKbId(collectionName);
            if (kbId == null || kbId.isBlank()) {
                return List.of();
            }
            int window = Math.min(1000, Math.max(topK * 2, 60));
            var primaryRows = searchBm25WithFallback(topK, window, Math.min(1000, window * 4),
                    depth -> chunks.searchKeywordsBm25(kbId, collectionName, question, topK, depth, asOf),
                    () -> chunks.searchKeywords(collectionName, question, topK, asOf));
            if (!hasExtra) {
                return primaryRows.stream()
                        .map(row -> lexicalHit(row, "keyword", row.distance()))
                        .toList();
            }
            var merged = new LinkedHashMap<String, KnowledgeChunkMapper.VectorHit>();
            primaryRows.forEach(row -> merged.putIfAbsent(row.id(), row));
            int perTermLimit = Math.max(5, Math.min(25, topK));
            List<String> excludedIds = List.copyOf(merged.keySet());
            var futures = extraTermWeights.entrySet().stream()
                    .filter(entry -> entry.getKey() != null && !entry.getKey().isBlank()
                            && entry.getValue() != null && entry.getValue() > 0.0)
                    .map(entry -> java.util.concurrent.CompletableFuture.supplyAsync(
                            () -> searchBm25Term(kbId, collectionName, question, entry.getKey(),
                                    excludedIds, perTermLimit, asOf),
                            EXPANSION_EXECUTOR))
                    .toList();
            for (var future : futures) {
                for (var row : future.join()) {
                    merged.putIfAbsent(row.id(), row);
                    if (merged.size() >= topK * 3) break;
                }
                if (merged.size() >= topK * 3) break;
            }
            return merged.values().stream()
                    .sorted(java.util.Comparator.comparingDouble(KnowledgeChunkMapper.VectorHit::distance).reversed())
                    .limit(topK)
                    .map(row -> lexicalHit(row, "keyword", row.distance()))
                    .toList();
        }
        int candidateLimit = Math.min(200, Math.max(topK * 5, 50));
        List<String> queryTerms = Sag2LexicalTokenizer.tokenizeQuery(question);
        long totalDocs = 0L;
        Map<String, Long> docFrequencies = Map.of();
        String sqlQuestion = question;
        if (queryTerms.size() > MAX_SQL_KEYWORD_TERMS) {
            totalDocs = getCachedTotalDocs(collectionName);
            if (totalDocs >= LARGE_CORPUS_PRUNE_THRESHOLD) {
                docFrequencies = getCachedTermDocFrequencies(collectionName, queryTerms);
                sqlQuestion = selectHighIdfSqlQuery(question, queryTerms, totalDocs, docFrequencies);
            }
        }
        var merged = new LinkedHashMap<String, KnowledgeChunkMapper.VectorHit>();
        var primaryRows = chunks.searchKeywords(collectionName, sqlQuestion, candidateLimit, asOf);
        if ((primaryRows == null || primaryRows.isEmpty()) && !sqlQuestion.equals(question)) {
            primaryRows = chunks.searchKeywords(collectionName, question, candidateLimit, asOf);
        }
        if (primaryRows != null) {
            for (var row : primaryRows) {
                merged.putIfAbsent(row.id(), row);
            }
        }
        if (hasExtra) {
            int perTermLimit =
                    Math.max(5, Math.min(25, candidateLimit / Math.max(1, extraTermWeights.size())));
            List<String> excludedIds = List.copyOf(merged.keySet());
            for (var entry : extraTermWeights.entrySet()) {
                String term = entry.getKey();
                double weight = entry.getValue() == null ? 0.0 : entry.getValue();
                if (term == null || term.isBlank() || weight <= 0.0) {
                    continue;
                }
                var expandedRows =
                        chunks.searchKeywordByTerm(
                                collectionName, question, term, excludedIds, perTermLimit, asOf);
                if (expandedRows != null) {
                    for (var row : expandedRows) {
                        merged.putIfAbsent(row.id(), row);
                        if (merged.size() >= candidateLimit + 50) {
                            break;
                        }
                    }
                }
                if (merged.size() >= candidateLimit + 50) {
                    break;
                }
            }
        }
        if (merged.isEmpty()) {
            return List.of();
        }
        var rows = List.copyOf(merged.values());
        if (rows.size() == 1) {
            return List.of(lexicalHit(rows.get(0), "keyword"));
        }
        var allQueryTerms = new java.util.LinkedHashSet<>(queryTerms);
        if (hasExtra) {
            for (var entry : extraTermWeights.entrySet()) {
                if (entry.getKey() != null
                        && !entry.getKey().isBlank()
                        && entry.getValue() != null
                        && entry.getValue() > 0.0) {
                    allQueryTerms.addAll(Sag2LexicalTokenizer.tokenizeQuery(entry.getKey()));
                }
            }
        }
        if (!allQueryTerms.isEmpty() && docFrequencies.isEmpty()) {
            if (totalDocs <= 0L) {
                totalDocs = getCachedTotalDocs(collectionName);
            }
            docFrequencies = getCachedTermDocFrequencies(collectionName, List.copyOf(allQueryTerms));
        }
        var candidates =
                rows.stream()
                        .map(
                                row -> {
                                    String[] split = splitHeadingAndBody(row.content());
                                    return new Sag2Bm25Scorer.Candidate<>(
                                            row,
                                            row.docName(),
                                            split[0],
                                            split[1],
                                            row.distance());
                                })
                        .toList();
        return Sag2Bm25Scorer.rank(question, extraTermWeights, candidates, totalDocs, docFrequencies)
                .stream()
                .limit(topK)
                .map(scored -> lexicalHit(scored.payload(), "keyword", scored.score()))
                .toList();
    }

    private static String selectHighIdfSqlQuery(
            String originalQuestion,
            List<String> queryTerms,
            long totalDocs,
            Map<String, Long> docFrequencies) {
        if (queryTerms == null || queryTerms.size() <= MAX_SQL_KEYWORD_TERMS || docFrequencies.isEmpty()) {
            return originalQuestion;
        }
        long maxDf = Math.max(100L, (long) (totalDocs * MAX_SQL_TERM_DF_RATIO));
        var existing = new ArrayList<Map.Entry<String, Long>>();
        for (String term : queryTerms) {
            long df = docFrequencies.getOrDefault(term, 0L);
            if (df > 0L) {
                existing.add(Map.entry(term, df));
            }
        }
        if (existing.isEmpty()) {
            return originalQuestion;
        }
        existing.sort(Map.Entry.comparingByValue());
        var selected = new ArrayList<String>(MAX_SQL_KEYWORD_TERMS);
        for (var entry : existing) {
            if (entry.getValue() <= maxDf) {
                selected.add(entry.getKey());
                if (selected.size() >= MAX_SQL_KEYWORD_TERMS) {
                    break;
                }
            }
        }
        if (selected.size() < 4) {
            for (var entry : existing) {
                if (!selected.contains(entry.getKey())) {
                    selected.add(entry.getKey());
                    if (selected.size() >= Math.min(MAX_SQL_KEYWORD_TERMS, existing.size())) {
                        break;
                    }
                }
            }
        }
        return selected.isEmpty() ? originalQuestion : String.join(" ", selected);
    }

    @Override
    public List<Hit> expandByTerms(
            String collectionName,
            String question,
            List<ExpansionSeed> seeds,
            java.util.Set<String> excludedChunkIds,
            int termLimit,
            int candidateLimit, OffsetDateTime asOf) {
        if (collectionName == null
                || collectionName.isBlank()
                || question == null
                || question.isBlank()
                || seeds == null
                || seeds.isEmpty()
                || termLimit < 1
                || candidateLimit < 1) {
            return List.of();
        }
        int cappedTerms = Math.min(termLimit, 20);
        int cappedCandidates = Math.min(candidateLimit, 200);
        var extractorSeeds =
                seeds.stream()
                        .map(s -> new Sag2ExpansionTermExtractor.Seed(s.chunkId(), s.content(), s.score()))
                        .toList();
        List<String> candidateTerms =
                Sag2ExpansionTermExtractor.collectCandidateTerms(question, extractorSeeds);
        if (candidateTerms.isEmpty()) {
            return List.of();
        }
        long totalDocs = getCachedTotalDocs(collectionName);
        List<String> dfQueryTerms =
                candidateTerms.size() > MAX_EXPANSION_DF_TERMS
                        ? candidateTerms.subList(0, MAX_EXPANSION_DF_TERMS)
                        : candidateTerms;
        Map<String, Long> docFrequencies =
                getCachedTermDocFrequencies(collectionName, dfQueryTerms);

        List<Sag2ExpansionTermExtractor.TermScore> terms =
                Sag2ExpansionTermExtractor.extract(
                        question, extractorSeeds, totalDocs, docFrequencies, cappedTerms);
        if (terms.isEmpty()) {
            return List.of();
        }

        List<String> excludedList =
                excludedChunkIds == null || excludedChunkIds.isEmpty()
                        ? List.of()
                        : List.copyOf(excludedChunkIds);
        boolean useBm25 = isBm25IndexAvailable();
        String kbId = useBm25 ? chunks.findKeywordEnabledKbId(collectionName) : null;
        if (useBm25 && (kbId == null || kbId.isBlank())) {
            return List.of();
        }
        int perTermLimit = Math.min(cappedCandidates, Math.max(5, (cappedCandidates / terms.size()) * 2 + 2));
        final String resolvedKbId = kbId;
        var futures =
                terms.stream()
                        .map(
                                term ->
                                        java.util.concurrent.CompletableFuture.supplyAsync(
                                                () -> {
                                                    var rows =
                                                            useBm25
                                                                    ? searchBm25Term(
                                                                            resolvedKbId,
                                                                            collectionName,
                                                                            question,
                                                                            term.term(),
                                                                            excludedList,
                                                                            perTermLimit, asOf)
                                                                    : chunks.searchKeywordByTerm(
                                                                            collectionName,
                                                                            question,
                                                                            term.term(),
                                                                            excludedList,
                                                                            perTermLimit, asOf);
                                                    return rows == null
                                                            ? List.<KnowledgeChunkMapper.VectorHit>of()
                                                            : rows;
                                                },
                                                EXPANSION_EXECUTOR))
                        .toList();
        var perTermLists = new java.util.ArrayList<List<KnowledgeChunkMapper.VectorHit>>(terms.size());
        for (var future : futures) {
            perTermLists.add(future.join());
        }

        // SAG2 Rank Interleaving: round-robin across bridge-term result lists to prevent single-term domination.
        var interleaved = new java.util.ArrayList<KnowledgeChunkMapper.VectorHit>(cappedCandidates);
        var seen = new java.util.HashSet<String>();
        if (excludedChunkIds != null) {
            seen.addAll(excludedChunkIds);
        }
        for (int rank = 0; rank < perTermLimit && interleaved.size() < cappedCandidates; rank++) {
            for (var list : perTermLists) {
                if (rank >= list.size()) {
                    continue;
                }
                var row = list.get(rank);
                if (seen.add(row.id())) {
                    interleaved.add(row);
                    if (interleaved.size() >= cappedCandidates) {
                        break;
                    }
                }
            }
        }
        if (interleaved.isEmpty()) {
            return List.of();
        }
        return interleaved.stream().map(row -> lexicalHit(row, "keyword_expansion")).toList();
    }

    private List<KnowledgeChunkMapper.VectorHit> searchBm25Term(
            String kbId, String collection, String question, String term, List<String> excluded,
            int limit, OffsetDateTime asOf) {
        int window = Math.min(400, Math.max(limit * 4, 40));
        return searchBm25WithFallback(limit, window, Math.min(400, window * 4),
                depth -> chunks.searchKeywordByTermBm25(kbId, collection, term, excluded, limit, depth, asOf),
                () -> chunks.searchKeywordByTerm(collection, question, term, excluded, limit, asOf));
    }

    private static List<KnowledgeChunkMapper.VectorHit> searchBm25WithFallback(
            int limit, int window, int widerWindow, IntFunction<List<KnowledgeChunkMapper.Bm25Row>> search,
            Supplier<List<KnowledgeChunkMapper.VectorHit>> qualifiedSearch) {
        var rows = search.apply(window);
        var hits = rows.stream().map(KnowledgeChunkMapper.Bm25Row::getHit).filter(java.util.Objects::nonNull).toList();
        boolean windowFull = !rows.isEmpty() && rows.get(0).isWindowFull();
        if (hits.size() < limit && windowFull && widerWindow > window) {
            rows = search.apply(widerWindow);
            hits = rows.stream().map(KnowledgeChunkMapper.Bm25Row::getHit).filter(java.util.Objects::nonNull).toList();
            windowFull = !rows.isEmpty() && rows.get(0).isWindowFull();
        }
        if (hits.size() >= limit || !windowFull) return hits;

        var byId = new LinkedHashMap<String, KnowledgeChunkMapper.VectorHit>();
        hits.forEach(hit -> byId.put(hit.id(), hit));
        qualifiedSearch.get().forEach(hit -> byId.putIfAbsent(hit.id(), hit));
        return byId.values().stream().limit(limit).toList();
    }

    private static String[] splitHeadingAndBody(String displayContent) {
        if (displayContent == null || displayContent.isEmpty()) {
            return new String[] {"", ""};
        }
        int sep = displayContent.indexOf("\n\n");
        if (sep > 0) {
            String first = displayContent.substring(0, sep);
            if (first.startsWith("#") || first.contains("\n#")) {
                return new String[] {first, displayContent.substring(sep + 2)};
            }
        }
        return new String[] {"", displayContent};
    }

    private Hit lexicalHit(KnowledgeChunkMapper.VectorHit row, String type) {
        return lexicalHit(row, type, row.distance());
    }

    private Hit lexicalHit(KnowledgeChunkMapper.VectorHit row, String type, double score) {
        return new Hit(
                row.id(),
                row.docId(),
                row.kbId(),
                row.content(),
                null,
                row.docName(),
                row.fileType(),
                locators(row.sourceLocators()),
                type,
                score,
                List.of(row.id()),
                List.of(row.id()),
                row.authorityTier(), row.versionLabel(), row.effectiveFrom(), row.effectiveTo(),
                row.publishedParseVersion());
    }

    private static final java.util.regex.Pattern ENTITY_TOKEN =
            java.util.regex.Pattern.compile("\\p{IsHan}|[\\p{L}\\p{N}&&[^\\p{IsHan}]]+");

    @Override
    public List<Hit> searchEntities(String collectionName, String question, int topK, OffsetDateTime asOf) {
        if (collectionName == null
                || collectionName.isBlank()
                || question == null
                || topK < 1
                || topK > 200) throw new ClientException("实体检索参数不合法");
        String normalized =
                java.text.Normalizer.normalize(question, java.text.Normalizer.Form.NFKC)
                        .toLowerCase(java.util.Locale.ROOT);
        var spans = new java.util.ArrayList<int[]>();
        var tokens = ENTITY_TOKEN.matcher(normalized);
        while (tokens.find()) spans.add(new int[] {tokens.start(), tokens.end()});
        // Match complete Latin words and short contiguous CJK names by indexed exact keys.
        var names = new java.util.LinkedHashSet<String>();
        for (int start = 0; start < spans.size() && names.size() < 4096; start++) {
            for (int end = start;
                    end < Math.min(start + 12, spans.size()) && names.size() < 4096;
                    end++) {
                int from = spans.get(start)[0], to = spans.get(end)[1];
                if (to - from > 256) break;
                if (normalized.codePointCount(from, to) >= 2)
                    names.add(normalized.substring(from, to));
            }
        }
        if (names.isEmpty()) return List.of();
        return chunks.searchEntities(collectionName, List.copyOf(names), topK, asOf).stream()
                .map(row -> lexicalHit(row, "entity"))
                .toList();
    }

    @Override
    public List<Hit> expand(String collectionName, List<Hit> ranked, OffsetDateTime asOf) {
        return new KnowledgeRetrievalContext(chunks, asOf).expand(collectionName, ranked);
    }

    @Override
    public List<Hit> retainCurrent(String collectionName, List<Hit> hits, OffsetDateTime asOf) {
        return new KnowledgeRetrievalContext(chunks, asOf).retainCurrent(collectionName, hits);
    }

    @Override
    public List<Hit> readDocument(String collection, Hit anchor, String phrase, int radius, OffsetDateTime asOf) {
        if (radius < 0 || radius > 4 || phrase.length() > 256 || phrase.isBlank() && radius == 0)
            throw new IllegalArgumentException("精读范围不合法");
        if (retainCurrent(collection, List.of(anchor), asOf).isEmpty()) return List.of();
        return chunks.readDocument(collection, anchor.docId(), anchor.chunkId(), anchor.publishedParseVersion(),
                        phrase, radius, asOf).stream()
                .map(row -> lexicalHit(row, "document")).toList();
    }

    @Override
    public List<Hit> readDocumentById(String collection, String documentId, String phrase,
                                      int radius, OffsetDateTime asOf) {
        if (documentId == null || documentId.isBlank()) return List.of();
        var row = chunks.firstServingChunk(collection, documentId, asOf);
        if (row == null) return List.of();
        var anchor = lexicalHit(row, "document");
        var result = new ArrayList<Hit>();
        result.add(anchor);
        String cleanPhrase = phrase == null ? "" : phrase.strip();
        int boundedRadius = Math.max(0, Math.min(radius, 4));
        if (!cleanPhrase.isBlank() || boundedRadius > 0) {
            result.addAll(readDocument(collection, anchor, cleanPhrase, boundedRadius, asOf));
        }
        return result.stream().limit(20).toList();
    }

    @Override
    public boolean hasPublishedVersionDrift(String collectionName, List<Hit> rejected, OffsetDateTime asOf) {
        var versioned = rejected.stream()
                .filter(hit -> hit.publishedParseVersion() != null && hit.docId() != null).toList();
        if (versioned.isEmpty()) return false;

        var ids = versioned.stream().map(Hit::docId).distinct().toList();
        var current = new HashMap<String, Long>();
        chunks.publishedVersions(collectionName, ids, asOf)
                .forEach(row -> current.put(row.docId(), row.version()));
        return versioned.stream().anyMatch(hit -> current.containsKey(hit.docId())
                && !current.get(hit.docId()).equals(hit.publishedParseVersion()));
    }

    private List<java.util.Map<String, Object>> locators(String value) {
        if (value == null) return List.of();
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(value, new com.fasterxml.jackson.core.type.TypeReference<>() {});
        } catch (Exception invalid) {
            throw new IllegalStateException("切片来源定位无效", invalid);
        }
    }

    // ==================== 业务流程: 结合业务权限状态的 PostgreSQL 向量检索 ====================
    @Override
    public List<Hit> search(String collectionName, float[] queryVector, int topK, OffsetDateTime asOf) {
        // 节点 1: 输入校验（空间非空、TopK范围在1~200、向量维度校验）
        if (collectionName == null || collectionName.isBlank())
            throw new ClientException("向量空间不能为空");
        if (topK < 1 || topK > 200) throw new ClientException("topK 必须在 1 到 200 之间");
        String vectorLiteral = toVectorLiteral(queryVector);
        List<KnowledgeChunkMapper.VectorHit> rows =
                readTransaction != null
                        ? readTransaction.execute(
                                status -> executeVectorSearch(collectionName, vectorLiteral, topK, asOf))
                        : executeVectorSearch(collectionName, vectorLiteral, topK, asOf);
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        return rows.stream().map(this::toVectorHit).toList();
    }

    @Override
    public List<List<Hit>> searchBatch(
            String collectionName, List<float[]> queryVectors, int topK, OffsetDateTime asOf) {
        if (queryVectors == null || queryVectors.isEmpty()) {
            return List.of();
        }
        if (queryVectors.size() == 1) {
            return List.of(search(collectionName, queryVectors.get(0), topK, asOf));
        }
        if (collectionName == null || collectionName.isBlank()) {
            throw new ClientException("向量空间不能为空");
        }
        if (topK < 1 || topK > 200) {
            throw new ClientException("topK 必须在 1 到 200 之间");
        }
        List<String> literals = new ArrayList<>(queryVectors.size());
        for (float[] vector : queryVectors) {
            literals.add(toVectorLiteral(vector));
        }
        List<List<KnowledgeChunkMapper.VectorHit>> grouped =
                readTransaction != null
                        ? readTransaction.execute(
                                status -> executeVectorSearchBatch(collectionName, literals, topK, asOf))
                        : executeVectorSearchBatch(collectionName, literals, topK, asOf);
        List<List<Hit>> results = new ArrayList<>(literals.size());
        for (List<KnowledgeChunkMapper.VectorHit> rows : grouped) {
            results.add(rows.isEmpty() ? List.of() : rows.stream().map(this::toVectorHit).toList());
        }
        return results;
    }

    private String toVectorLiteral(float[] queryVector) {
        if (queryVector == null || queryVector.length != vectorProperties.getDimension()) {
            throw new ClientException("查询向量维度不匹配");
        }
        StringJoiner literal = new StringJoiner(",", "[", "]");
        boolean nonzero = false;
        for (float value : queryVector) {
            if (!Float.isFinite(value)) throw new ClientException("查询向量包含非有限数值");
            nonzero |= value != 0;
            literal.add(Float.toString(value));
        }
        if (!nonzero) throw new ClientException("余弦检索不接受零向量");
        return literal.toString();
    }

    private List<List<KnowledgeChunkMapper.VectorHit>> executeVectorSearchBatch(
            String collectionName, List<String> literals, int topK, OffsetDateTime asOf) {
        boolean useAnn = chunks.hasAtLeastCollectionVectors(collectionName, EXACT_WINDOW_THRESHOLD, asOf);
        boolean iterativeScan = useAnn && readTransaction != null && supportsHnswIterativeScan();
        if (iterativeScan) {
            chunks.enableHnswIterativeScan();
        }
        List<KnowledgeChunkMapper.IndexedVectorHit> flat =
                useAnn
                        ? chunks.searchVectorsBatch(collectionName, literals, topK, asOf)
                        : chunks.searchVectorsExactInWindowBatch(collectionName, literals, topK, asOf);
        List<List<KnowledgeChunkMapper.VectorHit>> grouped = new ArrayList<>(literals.size());
        for (int i = 0; i < literals.size(); i++) {
            grouped.add(new ArrayList<>());
        }
        if (flat != null) {
            for (var item : flat) {
                if (item != null && item.hit() != null
                        && item.queryIndex() >= 0 && item.queryIndex() < literals.size()) {
                    grouped.get(item.queryIndex()).add(item.hit());
                }
            }
        }
        boolean anyShort = grouped.stream().anyMatch(rows -> rows.size() < topK);
        if (!anyShort) {
            return grouped;
        }
        int candidateLimit = annCandidateLimit(topK);
        if (useAnn && !iterativeScan) {
            Integer budget = chunks.hnswSearchBudget();
            if (budget != null && budget > 0) candidateLimit = Math.min(candidateLimit, budget);
        }
        boolean needsExactFallback =
                chunks.hasAtLeastCollectionVectors(collectionName, candidateLimit, asOf)
                        || chunks.hasStagedCollectionVectors(collectionName);
        if (!needsExactFallback) {
            return grouped;
        }
        for (int i = 0; i < literals.size(); i++) {
            if (grouped.get(i).size() < topK) {
                List<KnowledgeChunkMapper.VectorHit> exact =
                        chunks.searchVectorsExact(collectionName, literals.get(i), topK, asOf);
                grouped.set(i, exact == null ? List.of() : exact);
            }
        }
        return grouped;
    }

    private List<KnowledgeChunkMapper.VectorHit> executeVectorSearch(
            String collectionName, String vectorLiteral, int topK, OffsetDateTime asOf) {
        boolean useAnn = chunks.hasAtLeastCollectionVectors(collectionName, EXACT_WINDOW_THRESHOLD, asOf);
        boolean iterativeScan = useAnn && readTransaction != null && supportsHnswIterativeScan();
        if (iterativeScan) {
            chunks.enableHnswIterativeScan();
        }
        List<KnowledgeChunkMapper.VectorHit> rows = useAnn
                ? chunks.searchVectors(collectionName, vectorLiteral, topK, asOf)
                : chunks.searchVectorsExactInWindow(collectionName, vectorLiteral, topK, asOf);
        if (rows != null && rows.size() >= topK) return rows;
        int candidateLimit = annCandidateLimit(topK);
        // A non-iterative HNSW scan can stop at ef_search before filling the SQL window.
        if (useAnn && !iterativeScan) {
            Integer budget = chunks.hnswSearchBudget();
            if (budget != null && budget > 0) candidateLimit = Math.min(candidateLimit, budget);
        }
        if (chunks.hasAtLeastCollectionVectors(collectionName, candidateLimit, asOf)
                || chunks.hasStagedCollectionVectors(collectionName)) {
            return chunks.searchVectorsExact(collectionName, vectorLiteral, topK, asOf);
        }
        return rows;
    }

    private boolean supportsHnswIterativeScan() {
        Boolean cached = iterativeScanSupported;
        if (cached != null) {
            return cached;
        }
        boolean supported;
        try {
            supported = chunks.supportsHnswIterativeScan();
        } catch (RuntimeException ignored) {
            supported = false;
        }
        iterativeScanSupported = supported;
        return supported;
    }

    private static int annCandidateLimit(int topK) {
        return Math.min(
                ANN_MAX_CANDIDATES,
                Math.max(topK * ANN_CANDIDATE_MULTIPLIER, ANN_MIN_CANDIDATES));
    }

    private Hit toVectorHit(KnowledgeChunkMapper.VectorHit row) {
        return new Hit(
                row.id(),
                row.docId(),
                row.kbId(),
                row.content(),
                row.distance(),
                row.docName(),
                row.fileType(),
                locators(row.sourceLocators()), "vector", null, List.of(row.id()), List.of(row.id()),
                row.authorityTier(), row.versionLabel(), row.effectiveFrom(), row.effectiveTo(),
                row.publishedParseVersion());
    }
}
