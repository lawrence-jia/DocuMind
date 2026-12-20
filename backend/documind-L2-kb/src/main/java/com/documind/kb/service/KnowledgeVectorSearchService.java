package com.documind.kb.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 知识库统一向量检索入口。后续 RAG 召回应复用此入口，不能绕过启停/删除过滤直接查向量表。
 * 状态属于知识库业务，因此跨业务表的可见性判断放在 L2，不让 L1 仓储依赖业务实体。
 */
public interface KnowledgeVectorSearchService {
    /**
     * 按余弦距离返回指定空间中允许检索的分块，过滤在 SQL LIMIT 之前完成。
     * @param collectionName 知识库逻辑空间
     * @param queryVector 已计算好的非零、有限值查询向量，维度必须匹配部署配置
     * @param topK 结果上限，1～200
     */
    default List<Hit> search(String collectionName, float[] queryVector, int topK) {
        return search(collectionName, queryVector, topK, OffsetDateTime.now(ZoneOffset.UTC));
    }
    List<Hit> search(String collectionName, float[] queryVector, int topK, OffsetDateTime asOf);

    /**
     * 批量向量检索：输入多个查询向量，按输入顺序独立返回各自 Top-K 命中列表。
     * 默认逐条回退到 {@link #search(String, float[], int, OffsetDateTime)}。
     */
    default List<List<Hit>> searchBatch(
            String collectionName, List<float[]> queryVectors, int topK, OffsetDateTime asOf) {
        if (queryVectors == null || queryVectors.isEmpty()) {
            return List.of();
        }
        return queryVectors.stream().map(v -> search(collectionName, v, topK, asOf)).toList();
    }

    /** Sparse rank is independent of cosine distance. */
    default List<Hit> searchKeywords(String collectionName, String question, int topK) {
        return searchKeywords(collectionName, question, topK, OffsetDateTime.now(ZoneOffset.UTC));
    }
    List<Hit> searchKeywords(String collectionName, String question, int topK, OffsetDateTime asOf);

    /** Sparse rank augmented with weighted synonym and vocabulary expansion terms. */
    default List<Hit> searchKeywordsExpanded(
            String collectionName, String question, Map<String, Double> extraTermWeights, int topK) {
        return searchKeywordsExpanded(collectionName, question, extraTermWeights, topK, OffsetDateTime.now(ZoneOffset.UTC));
    }
    List<Hit> searchKeywordsExpanded(
            String collectionName, String question, Map<String, Double> extraTermWeights, int topK, OffsetDateTime asOf);

    /** SAG2 multi-hop bridge-term expansion with seen-chunk exclusion and rank interleaving. */
    default List<Hit> expandByTerms(String collectionName, String question, List<ExpansionSeed> seeds,
                                    Set<String> excludedChunkIds, int termLimit, int candidateLimit) {
        return expandByTerms(collectionName, question, seeds, excludedChunkIds, termLimit,
                candidateLimit, OffsetDateTime.now(ZoneOffset.UTC));
    }
    List<Hit> expandByTerms(String collectionName, String question, List<ExpansionSeed> seeds,
                            Set<String> excludedChunkIds, int termLimit, int candidateLimit, OffsetDateTime asOf);

    /** Native graph entity matches return original chunks with source coordinates. */
    default List<Hit> searchEntities(String collectionName, String question, int topK) {
        return searchEntities(collectionName, question, topK, OffsetDateTime.now(ZoneOffset.UTC));
    }
    List<Hit> searchEntities(String collectionName, String question, int topK, OffsetDateTime asOf);

    /** Called only after ranking; returns current, scoped source bodies and provenance. */
    default List<Hit> expand(String collectionName, List<Hit> ranked) {
        return expand(collectionName, ranked, OffsetDateTime.now(ZoneOffset.UTC));
    }
    List<Hit> expand(String collectionName, List<Hit> ranked, OffsetDateTime asOf);

    /** Verifies all provenance against the current publication in a fresh read. */
    List<Hit> retainCurrent(String collectionName, List<Hit> hits, OffsetDateTime asOf);

    /** Read around a previously shown chunk, or find a literal phrase in the same published document. */
    List<Hit> readDocument(String collectionName, Hit anchor, String phrase, int radius, OffsetDateTime asOf);

    /** Read a currently published document by a server-issued doc:// handle. */
    default List<Hit> readDocumentById(String collectionName, String documentId, String phrase,
                                       int radius, OffsetDateTime asOf) {
        return List.of();
    }

    /** Whether a rejected hit's document now serves a different publication. */
    boolean hasPublishedVersionDrift(String collectionName, List<Hit> rejected, OffsetDateTime asOf);

    record ExpansionSeed(String chunkId, String content, double score) {}

    record Hit(String chunkId, String docId, String kbId, String content, Double distance,
               String docName, String fileType, List<Map<String, Object>> sourceLocators,
               String sourceType, Double score, List<String> matchedChunkIds, List<String> contextChunkIds,
               Integer authorityTier, String versionLabel, OffsetDateTime effectiveFrom,
               OffsetDateTime effectiveTo, Long publishedParseVersion) {
        public Hit(String chunkId, String docId, String kbId, String content, Double distance,
                   String docName, String fileType, List<Map<String, Object>> sourceLocators,
                   String sourceType, Double score, List<String> matchedChunkIds, List<String> contextChunkIds) {
            this(chunkId, docId, kbId, content, distance, docName, fileType, sourceLocators, sourceType,
                    score, matchedChunkIds, contextChunkIds, null, null, null, null, null);
        }

        public Hit(String chunkId, String docId, String kbId, String content, double distance,
                   String docName, String fileType, List<Map<String, Object>> sourceLocators) {
            this(chunkId, docId, kbId, content, distance, docName, fileType, sourceLocators,
                    "vector", null, List.of(chunkId), List.of(chunkId));
        }

        public Hit(String chunkId, String docId, String kbId, String content, double distance,
                   String docName, String fileType) {
            this(chunkId, docId, kbId, content, distance, docName, fileType, List.of());
        }

        public Hit withContext(String chunkId, String content, List<Map<String, Object>> locators,
                               List<String> matches, List<String> contexts) {
            return new Hit(chunkId, docId, kbId, content, distance, docName, fileType, locators,
                    sourceType, score, matches, contexts, authorityTier, versionLabel,
                    effectiveFrom, effectiveTo, publishedParseVersion);
        }
    }
}
