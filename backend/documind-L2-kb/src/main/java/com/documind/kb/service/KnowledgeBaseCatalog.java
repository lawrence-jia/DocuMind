package com.documind.kb.service;

import java.util.List;

/** L2 对其他业务层提供的共享库只读边界；L3 不直接依赖知识库 Mapper/DO。 */
public interface KnowledgeBaseCatalog {
    List<Scope> listReady();
    Scope requireReady(String kbId);
    List<Document> listDocuments(String kbId, int limit);

    /** Collection 和 Embedding 模型由服务端确定；HTTP 选择列表只展示 id/name。 */
    record Scope(String id, String name, String collectionName, String embeddingModel,
                 boolean vectorEnabled, boolean keywordEnabled, FallbackPolicy fallbackPolicy) {
        public Scope(String id, String name, String collectionName, String embeddingModel, boolean vector, boolean keyword) {
            this(id, name, collectionName, embeddingModel, vector, keyword, FallbackPolicy.STRICT_ABSTAIN);
        }
        public Scope(String id, String name, String collectionName, String embeddingModel) {
            this(id, name, collectionName, embeddingModel, true, true);
        }
    }
    record Document(String id, String name, String fileType, int chunkCount, String status, String summary) {}
}
