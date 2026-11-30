package com.documind.kb.service.impl;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.repository.vector.config.RagVectorProperties;

import lombok.RequiredArgsConstructor;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.StringJoiner;

/**
 * pgvector 检索的业务过滤：向量保留不等于允许返回，业务表是启停状态的唯一来源。
 *
 * <p>当前使用 MATERIALIZED CTE 先筛出有效集合，再精确计算余弦距离并取 TopK， 避免 HNSW 先取有限候选、过滤后不足 TopK 的问题。代价是此基线不走 HNSW
 * 近似排序， 大规模数据后续需要测量并引入带充分候选/回退机制的 ANN 路径，不能为了性能省略过滤。 查询遵循 PostgreSQL
 * 语句快照；禁用提交后的新查询会过滤，已开始的查询不被追溯取消。
 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "rag.vector.type", havingValue = "pg", matchIfMissing = true)
public class PgKnowledgeVectorSearchService implements KnowledgeVectorSearchService {
    private final KnowledgeChunkMapper chunks;
    private final RagVectorProperties vectorProperties;

    @Override
    public List<Hit> searchKeywords(String collectionName, String question, int topK) {
        return searchKeywordsExpanded(collectionName, question, java.util.Map.of(), topK);
    }

    @Override
    public List<Hit> searchKeywordsExpanded(
            String collectionName,
            String question,
            java.util.Map<String, Double> extraTermWeights,
            int topK) {
        if (collectionName == null
                || collectionName.isBlank()
                || question == null
                || question.isBlank()
                || topK < 1
                || topK > 200) throw new ClientException("全文检索参数不合法");
        int candidateLimit = Math.min(200, Math.max(topK * 5, 50));
        var merged = new java.util.LinkedHashMap<String, KnowledgeChunkMapper.VectorHit>();
        var primaryRows = chunks.searchKeywords(collectionName, question, candidateLimit);
        if (primaryRows != null) {
            for (var row : primaryRows) {
                merged.putIfAbsent(row.id(), row);
            }
        }
        if (extraTermWeights != null && !extraTermWeights.isEmpty()) {
            int perTermLimit = Math.max(5, Math.min(25, candidateLimit / Math.max(1, extraTermWeights.size())));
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
        var allQueryTerms = new java.util.LinkedHashSet<>(Sag2LexicalTokenizer.tokenizeQuery(question));
        if (extraTermWeights != null) {
            for (var entry : extraTermWeights.entrySet()) {
                if (entry.getKey() != null
                        && !entry.getKey().isBlank()
                        && entry.getValue() != null
                        && entry.getValue() > 0.0) {
                    allQueryTerms.addAll(Sag2LexicalTokenizer.tokenizeQuery(entry.getKey()));
                }
            }
        }
        long totalDocs = 0L;
        var docFrequencies = new java.util.HashMap<String, Long>();
        if (!allQueryTerms.isEmpty()) {
            totalDocs = chunks.countEligibleKeywordChunks(collectionName);
            var dfRows = chunks.countKeywordTermDocs(collectionName, List.copyOf(allQueryTerms));
            if (dfRows != null) {
                for (var df : dfRows) {
                    if (df != null && df.term() != null) {
                        docFrequencies.put(df.term(), df.docCount());
                    }
                }
            }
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
        return Sag2Bm25Scorer.rank(
                        question, extraTermWeights, candidates, totalDocs, docFrequencies)
                .stream()
                .limit(topK)
                .map(scored -> lexicalHit(scored.payload(), "keyword", scored.score()))
                .toList();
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
        long totalDocs = chunks.countEligibleKeywordChunks(collectionName);
        var docFrequencies = new java.util.HashMap<String, Long>();
        List<String> dfQueryTerms =
                candidateTerms.size() > 256 ? candidateTerms.subList(0, 256) : candidateTerms;
        var dfRows = chunks.countKeywordTermDocs(collectionName, dfQueryTerms);
        if (dfRows != null) {
            for (var df : dfRows) {
                if (df != null && df.term() != null) {
                    docFrequencies.put(df.term(), df.docCount());
                }
            }
        }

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
        int perTermLimit = Math.min(cappedCandidates, Math.max(5, (cappedCandidates / terms.size()) * 2 + 2));
        var perTermLists = new java.util.ArrayList<List<KnowledgeChunkMapper.VectorHit>>(terms.size());
        for (var term : terms) {
            var rows =
                    chunks.searchKeywordByTerm(
                            collectionName, question, term.term(), excludedList, perTermLimit);
            perTermLists.add(rows == null ? List.of() : rows);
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

    @Override
    public List<Hit> searchWikiSources(String collectionName, String question, int topK) {
        if (collectionName == null
                || collectionName.isBlank()
                || question == null
                || question.isBlank()
                || topK < 1
                || topK > 200) throw new ClientException("Wiki 检索参数不合法");
        return chunks.searchWikiSources(collectionName, question, topK).stream()
                .map(row -> lexicalHit(row, "wiki_source"))
                .toList();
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

        // 节点 3: 数据库内联执行 MATERIALIZED CTE 联合业务表过滤与向量距离排序
        // 先在 CTE 内部筛除已删除/已禁用的知识库、文档与切片，再计算余弦距离 (<=>) 取 TopK，杜绝召回坍塌
        return chunks.searchVectors(collectionName, literal.toString(), topK).stream()
                .map(
                        row ->
                                new Hit(
                                        row.id(),
                                        row.docId(),
                                        row.kbId(),
                                        row.content(),
                                        row.distance(),
                                        row.docName(),
                                        row.fileType(),
                                        locators(row.sourceLocators())))
                .toList();
    }
}
