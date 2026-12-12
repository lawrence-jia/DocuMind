package com.documind.kb.controller.dto;

import lombok.Data;

/**
 * 知识库分页查询请求
 */
@Data
public class KnowledgeBasePageDTO {
    private long current = 1;
    private long size = 10;

    /**
     * 知识库名称（支持模糊匹配）
     */
    private String name;
}
