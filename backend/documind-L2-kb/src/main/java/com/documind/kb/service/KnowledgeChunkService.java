package com.documind.kb.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.documind.kb.controller.dto.KnowledgeChunkBatchRequest;
import com.documind.kb.controller.dto.KnowledgeChunkCreateRequest;
import com.documind.kb.controller.dto.KnowledgeChunkPageRequest;
import com.documind.kb.controller.dto.KnowledgeChunkUpdateRequest;
import com.documind.kb.controller.vo.KnowledgeChunkVO;

/**
 * 知识库 Chunk 服务接口
 */
public interface KnowledgeChunkService {

    /**
     * 分页查询 Chunk 列表
     *
     * @param docId        文档 ID
     * @param requestParam 分页及过滤参数
     * @return 分块分页结果
     */
    IPage<KnowledgeChunkVO> pageQuery(String docId, KnowledgeChunkPageRequest requestParam);

    /**
     * 新增单个 Chunk
     *
     * @param docId        文档 ID
     * @param requestParam 创建请求参数
     * @return 新建的 Chunk VO
     */
    KnowledgeChunkVO create(String docId, KnowledgeChunkCreateRequest requestParam);

    /**
     * 更新单个 Chunk 内容
     *
     * @param docId        文档 ID
     * @param chunkId      分块 ID
     * @param requestParam 更新请求参数
     */
    void update(String docId, String chunkId, KnowledgeChunkUpdateRequest requestParam);

    /**
     * 删除单个 Chunk
     *
     * @param docId   文档 ID
     * @param chunkId 分块 ID
     */
    void delete(String docId, String chunkId);

    /**
     * 启用或禁用单条 Chunk
     *
     * @param docId   文档 ID
     * @param chunkId 分块 ID
     * @param enabled 目标状态
     */
    void enableChunk(String docId, String chunkId, boolean enabled);

    /**
     * 批量启用或禁用 Chunk
     *
     * @param docId        文档 ID
     * @param requestParam 批量请求参数（chunkIds 列表）
     * @param enabled      目标状态
     */
    void batchToggleEnabled(String docId, KnowledgeChunkBatchRequest requestParam, boolean enabled);

    /**
     * 根据文档 ID 更新其下所有 Chunk 启用状态
     *
     * @param docId   文档 ID
     * @param kbId    知识库 ID
     * @param enabled 目标状态
     */
    void updateEnabledByDocId(String docId, String kbId, boolean enabled);

    /**
     * 根据文档 ID 删除其下所有 Chunk
     *
     * @param docId 文档 ID
     */
    void deleteByDocId(String docId);
}
