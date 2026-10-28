package com.documind.repository.vector;

import com.documind.repository.vector.model.VectorSpaceId;
import com.documind.repository.vector.model.VectorSpaceSpec;

/**
 * 向量空间管理接口（管理平面）
 */
public interface VectorStoreAdmin {

    /**
     * 确保向量空间（表/集合/索引）存在；不存在则自动创建
     *
     * @param spec 向量空间定义
     */
    void ensureVectorSpace(VectorSpaceSpec spec);

    /**
     * 判断后端物理存储是否就绪；PG 使用共享表，不代表逻辑知识库已初始化，也不要求存在向量行。
     *
     * @param spaceId 空间标识
     * @return true 存在 / false 不存在
     */
    boolean vectorSpaceExists(VectorSpaceId spaceId);

    /**
     * 删除整个向量空间或清理该空间下的数据
     *
     * @param collectionName 向量空间名称
     */
    void dropVectorSpace(String collectionName);
}
