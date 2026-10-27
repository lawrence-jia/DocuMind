package com.documind.repository.vector.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 向量空间规格说明
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class VectorSpaceSpec {

    /**
     * 向量空间标识
     */
    private VectorSpaceId spaceId;

    /**
     * 向量维度（默认 1536）
     */
    @Builder.Default
    private int dimension = 1536;

    /**
     * 备注说明
     */
    private String remark;
}
