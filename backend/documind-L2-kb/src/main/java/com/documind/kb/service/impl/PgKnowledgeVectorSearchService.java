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
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;

/**
 * pgvector 检索的业务过滤：向量保留不等于允许返回，业务表是启停状态的唯一来源。
 *
 * <p>检索采用两阶段路径以兼顾 HNSW 索引性能与业务过滤正确性：先在内层单表 {@code ann} CTE 按 {@code collection_name}
 * 获取有序 ANN 候选（在 pgvector 0.8+ 只读事务中开启 {@code hnsw.iterative_scan=relaxed_order} 避免 {@code ef_search}
 * 提前截断），再在外层关联文档/分块/知识库业务表完成启停与祖先约束过滤及展示正文拼接；当集合向量达到候选上限且后过滤导致不足
 * {@code topK} 时，自动回退至 {@code MATERIALIZED} 精确路径兜底，避免召回坍塌。
 * 查询遵循 PostgreSQL 语句快照；禁用提交后的新查询会过滤，已开始的查询不被追溯取消。
 */
@Service
@ConditionalOnProperty(name = "rag.vector.type", havingValue = "pg", matchIfMissing = true)
public class PgKnowledgeVectorSearchService implements KnowledgeVectorSearchService {
    private static final int ANN_MIN_CANDIDATES = 80;
    private static final int ANN_CANDIDATE_MULTIPLIER = 4;
    private static final int ANN_MAX_CANDIDATES = 1000;
    private static final int MAX_EXPANSION_DF_TERMS = 64;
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
    public List<Hit> searchKeywords(String collectionName, String question, int topK) {
        return searchKeywordsExpanded(collectionName, question, Map.of(), topK);
    }

    @Override
    public List<Hit> searchKeywordsExpanded(
            String collectionName,
            String question,
            Map<String, Double> extraTermWeights,
            int topK) {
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
            var primary = new java.util.LinkedHashMap<String, KnowledgeChunkMapper.VectorHit>();
            var primaryRows = chunks.searchKeywordsBm25(kbId, collectionName, question, topK);
            double primaryFloor = Double.POSITIVE_INFINITY;
            if (primaryRows != null) {
                for (var row : primaryRows) {
                    if (primary.putIfAbsent(row.id(), row) == null) {
                        primaryFloor = Math.min(primaryFloor, row.distance());
                    }
                }
            }
            var orderedPrimary =
                    primary.values().stream()
                            .sorted(
                                    java.util.Comparator.comparingDouble(
                                                    KnowledgeChunkMapper.VectorHit::distance)
                                            .reversed())
                            .limit(topK)
                            .map(row -> lexicalHit(row, "keyword", row.distance()))
                            .toList();
            if (!hasExtra) {
                return orderedPrimary;
            }
            int perTermLimit = Math.max(5, Math.min(20, topK));
            List<String> excludedIds = List.copyOf(primary.keySet());
            var validTerms =
                    extraTermWeights.entrySet().stream()
                            .filter(
                                    e ->
                                            e.getKey() != null
                                                    && !e.getKey().isBlank()
                                                    && e.getValue() != null
                                                    && e.getValue() > 0.0)
                            .toList();
            if (validTerms.isEmpty()) {
                return orderedPrimary;
            }
            record TermRows(double weight, List<KnowledgeChunkMapper.VectorHit> rows) {}
            var futures =
                    validTerms.stream()
                            .map(
                                    entry ->
                                            java.util.concurrent.CompletableFuture.supplyAsync(
                                                    () -> {
                                                        var rows =
                                                                chunks.searchKeywordByTermBm25(
                                                                        kbId,
                                                                        collectionName,
                                                                        entry.getKey(),
                                                                        excludedIds,
                                                                        perTermLimit);
                                                        return new TermRows(
                                                                entry.getValue(),
                                                                rows == null ? List.of() : rows);
                                                    },
                                                    EXPANSION_EXECUTOR))
                            .toList();
            // Discount expanded-term hits so they never displace primary exact-query hits on incomparable BM25 scales.
            double effectiveFloor = primary.isEmpty() ? 1.0 : primaryFloor;
            var supplementalById =
                    new java.util.LinkedHashMap<String, KnowledgeChunkMapper.VectorHit>();
            for (var future : futures) {
                var tr = future.join();
                double discountFactor =
                        primary.isEmpty() ? tr.weight() : Math.min(0.95, tr.weight());
                for (var row : tr.rows()) {
                    if (primary.containsKey(row.id())) {
                        continue;
                    }
                    double discountedScore =
                            primary.isEmpty()
                                    ? row.distance() * discountFactor
                                    : Math.min(
                                            row.distance() * tr.weight(),
                                            effectiveFloor * discountFactor);
                    var discountedRow =
                            new KnowledgeChunkMapper.VectorHit(
                                    row.id(),
                                    row.docId(),
                                    row.kbId(),
                                    row.content(),
                                    row.docName(),
                                    row.fileType(),
                                    discountedScore,
                                    row.sourceLocators());
                    supplementalById.merge(
                            row.id(),
                            discountedRow,
                            (a, b) -> a.distance() >= b.distance() ? a : b);
                }
            }
            int supplementalCap = primary.isEmpty() ? topK : Math.max(5, Math.min(15, topK / 2));
            var orderedSupplemental =
                    supplementalById.values().stream()
                            .sorted(
                                    java.util.Comparator.comparingDouble(
                                                    KnowledgeChunkMapper.VectorHit::distance)
                                            .reversed())
                            .limit(supplementalCap)
                            .map(row -> lexicalHit(row, "keyword", row.distance()))
                            .toList();
            if (orderedPrimary.isEmpty()) {
                return orderedSupplemental;
            }
            if (orderedSupplemental.isEmpty()) {
                return orderedPrimary;
            }
            var combined = new java.util.ArrayList<Hit>(orderedPrimary.size() + orderedSupplemental.size());
            combined.addAll(orderedPrimary);
            combined.addAll(orderedSupplemental);
            return List.copyOf(combined);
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
        var merged = new java.util.LinkedHashMap<String, KnowledgeChunkMapper.VectorHit>();
        var primaryRows = chunks.searchKeywords(collectionName, sqlQuestion, candidateLimit);
        if ((primaryRows == null || primaryRows.isEmpty()) && !sqlQuestion.equals(question)) {
            primaryRows = chunks.searchKeywords(collectionName, question, candidateLimit);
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
                                collectionName, question, term, excludedIds, perTermLimit);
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
            int candidateLimit) {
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
                                                                    ? chunks.searchKeywordByTermBm25(
                                                                            resolvedKbId,
                                                                            collectionName,
                                                                            term.term(),
                                                                            excludedList,
                                                                            perTermLimit)
                                                                    : chunks.searchKeywordByTerm(
                                                                            collectionName,
                                                                            question,
                                                                            term.term(),
                                                                            excludedList,
                                                                            perTermLimit);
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
                List.of(row.id()));
    }

    private static final java.util.regex.Pattern ENTITY_TOKEN =
            java.util.regex.Pattern.compile("\\p{IsHan}|[\\p{L}\\p{N}&&[^\\p{IsHan}]]+");

    @Override
    public List<Hit> searchEntities(String collectionName, String question, int topK) {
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
        return chunks.searchEntities(collectionName, List.copyOf(names), topK).stream()
                .map(row -> lexicalHit(row, "entity"))
                .toList();
    }

    @Override
    public List<Hit> expand(String collectionName, List<Hit> ranked) {
        return new KnowledgeRetrievalContext(chunks).expand(collectionName, ranked);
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
    public List<Hit> search(String collectionName, float[] queryVector, int topK) {
        // 节点 1: 输入校验（空间非空、TopK范围在1~200、向量维度校验）
        if (collectionName == null || collectionName.isBlank())
            throw new ClientException("向量空间不能为空");
        if (topK < 1 || topK > 200) throw new ClientException("topK 必须在 1 到 200 之间");
        if (queryVector == null || queryVector.length != vectorProperties.getDimension()) {
            throw new ClientException("查询向量维度不匹配");
        }
        // 节点 2: 序列化为 PostgreSQL vector 文本格式 "[0.123, -0.456, ...]"
        StringJoiner literal = new StringJoiner(",", "[", "]");
        boolean nonzero = false;
        for (float value : queryVector) {
            if (!Float.isFinite(value)) throw new ClientException("查询向量包含非有限数值");
            nonzero |= value != 0;
            literal.add(Float.toString(value));
        }
        if (!nonzero) throw new ClientException("余弦检索不接受零向量");

        // 节点 3: 先经单表 ann CTE 走 HNSW / collection 索引取有序候选，再关联业务表过滤并拼接展示正文；
        // 若集合向量达到候选上限且后过滤导致不足 topK，则自动回退 MATERIALIZED 精确路径兜底，避免召回坍塌
        String vectorLiteral = literal.toString();
        List<KnowledgeChunkMapper.VectorHit> rows =
                readTransaction != null
                        ? readTransaction.execute(
                                status -> executeVectorSearch(collectionName, vectorLiteral, topK))
                        : executeVectorSearch(collectionName, vectorLiteral, topK);
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        return rows.stream().map(this::toVectorHit).toList();
    }

    private List<KnowledgeChunkMapper.VectorHit> executeVectorSearch(
            String collectionName, String vectorLiteral, int topK) {
        if (readTransaction != null && supportsHnswIterativeScan()) {
            chunks.enableHnswIterativeScan();
        }
        List<KnowledgeChunkMapper.VectorHit> rows =
                chunks.searchVectors(collectionName, vectorLiteral, topK);
        int candidateLimit = annCandidateLimit(topK);
        if ((rows == null ? 0 : rows.size()) < topK
                && chunks.hasAtLeastCollectionVectors(collectionName, candidateLimit)) {
            return chunks.searchVectorsExact(collectionName, vectorLiteral, topK);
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
                locators(row.sourceLocators()));
    }
}
