package com.documind.repository.vector;

import com.documind.repository.vector.model.VectorChunk;

import java.util.List;

/**
 * 向量存储服务接口（数据平面）
 */
public interface VectorStoreService {
    /** 返回集合中已有向量的模型空间；历史向量可能未记录签名。 */
    String knownModelSignature(String collectionName);


    /**
     * 批量建立文档分块的向量索引
     *
     * @param collectionName 向量空间名称（对应知识库 collectionName）
     * @param docId          文档唯一标识
     * @param chunks         包含 embedding 的切片列表
     */
    void indexDocumentChunks(String collectionName, String docId, List<VectorChunk> chunks);

    /**
     * 更新单个分块的向量索引
     *
     * @param collectionName 向量空间名称
     * @param docId          文档唯一标识
     * @param chunk          待更新的切片
     */
    void updateChunk(String collectionName, String docId, VectorChunk chunk);

    /**
     * 删除文档关联的所有向量
     *
     * @param collectionName 向量空间名称
     * @param docId          文档唯一标识
     */
    void deleteDocumentVectors(String collectionName, String docId);

    /**
     * 根据 chunkId 删除单个切片的向量索引
     *
     * @param collectionName 向量空间名称
     * @param chunkId        切片唯一标识
     */
    void deleteChunkById(String collectionName, String chunkId);

    /**
     * 批量删除切片向量
     *
     * @param collectionName 向量空间名称
     * @param chunkIds       切片 ID 列表
     */
    void deleteChunksByIds(String collectionName, List<String> chunkIds);
}
