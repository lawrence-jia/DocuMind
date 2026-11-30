package com.documind.kb.service;

import java.util.List;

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
    List<Hit> search(String collectionName, float[] queryVector, int topK);

    /** Sparse rank is independent of cosine distance. */
    default List<Hit> searchKeywords(String collectionName,String question,int topK){return List.of();}
    /** Sparse rank augmented with weighted synonym/vector-expanded terms (Table 1 & Table 2). */
    default List<Hit> searchKeywordsExpanded(
            String collectionName,
            String question,
            java.util.Map<String, Double> extraTermWeights,
            int topK) {
        return searchKeywords(collectionName, question, topK);
    }
    /** SAG2 multi-hop bridge-term expansion with seen-chunk exclusion and rank interleaving. */
    default List<Hit> expandByTerms(
            String collectionName,
            String question,
            List<ExpansionSeed> seeds,
            java.util.Set<String> excludedChunkIds,
            int termLimit,
            int candidateLimit) {
        return List.of();
    }
    /** Native graph entity matches return original chunks with source coordinates. */
    default List<Hit> searchEntities(String collectionName, String question, int topK) { return List.of(); }
    /** Wiki may guide recall to valid source chunks, which supply the answer evidence. */
    default List<Hit> searchWikiSources(String collectionName, String question, int topK) { return List.of(); }
    /** Called only after ranking; returns current, scoped source bodies and provenance. */
    default List<Hit> expand(String collectionName,List<Hit> ranked){return ranked;}

    record ExpansionSeed(String chunkId, String content, double score) {}

    record Hit(String chunkId,String docId,String kbId,String content,Double distance,String docName,String fileType,
               List<java.util.Map<String,Object>> sourceLocators,String sourceType,Double score,List<String> matchedChunkIds,List<String> contextChunkIds) {
        public Hit(String chunkId,String docId,String kbId,String content,double distance,String docName,String fileType,List<java.util.Map<String,Object>> sourceLocators){this(chunkId,docId,kbId,content,distance,docName,fileType,sourceLocators,"vector",null,List.of(chunkId),List.of(chunkId));}
        public Hit(String chunkId,String docId,String kbId,String content,double distance,String docName,String fileType){this(chunkId,docId,kbId,content,distance,docName,fileType,List.of());}
    }
}
