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

    /** distance 越小越相似；chunkId 是关系表与向量表共用的分块 ID。 */
    record Hit(String chunkId, String docId, String kbId, String content, double distance, String docName, String fileType) {}
}
