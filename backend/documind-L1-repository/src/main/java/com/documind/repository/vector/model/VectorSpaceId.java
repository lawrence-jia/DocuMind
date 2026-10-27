package com.documind.repository.vector.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 向量空间逻辑标识
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class VectorSpaceId {

    /**
     * 逻辑名称：对业务层暴露的名字，对应知识库的 collectionName
     * 例如：kb_employee_policy
     */
    private String logicalName;

    /**
     * 可选：命名空间 / 数据库 / 索引前缀
     */
    private String namespace;
}
