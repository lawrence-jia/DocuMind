package com.documind.kb.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.documind.kb.controller.dto.KnowledgeDocumentPageRequest;
import com.documind.kb.controller.dto.KnowledgeDocumentUpdateRequest;
import com.documind.kb.controller.dto.KnowledgeDocumentUploadDTO;
import com.documind.kb.controller.vo.KnowledgeDocumentChunkLogVO;
import com.documind.kb.controller.vo.KnowledgeDocumentSearchVO;
import com.documind.kb.controller.vo.KnowledgeDocumentVO;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * 知识库文档服务接口
 */
public interface KnowledgeDocumentService {

    /**
     * 上传并创建文档
     */
    KnowledgeDocumentVO upload(String kbId, KnowledgeDocumentUploadDTO requestParam, MultipartFile file);

    /**
     * 发送 MQ 异步分块任务
     */
    void startChunk(String docId);

    /**
     * 执行分块任务（MQ 消费者调用）
     */
    void executeChunk(String docId);

    /**
     * 删除文档
     */
    void delete(String docId);

    /**
     * 获取文档详情
     */
    KnowledgeDocumentVO get(String docId);

    /**
     * 更新文档基础信息
     */
    void update(String docId, KnowledgeDocumentUpdateRequest requestParam);

    /**
     * 分页查询文档
     */
    IPage<KnowledgeDocumentVO> page(String kbId, KnowledgeDocumentPageRequest requestParam);

    /**
     * 启用 / 禁用文档
     */
    void enable(String docId, boolean enabled);

    /**
     * 全局关键字检索文档
     */
    List<KnowledgeDocumentSearchVO> search(String keyword, int limit);

    /**
     * 分页查询分块日志
     */
    IPage<KnowledgeDocumentChunkLogVO> getChunkLogs(String docId, Page<KnowledgeDocumentChunkLogVO> page);

    /**
     * 预览文档原始内容
     */
    String preview(String docId);
}
