package com.documind.kb.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.documind.kb.controller.dto.KnowledgeChunkPageDTO;
import com.documind.kb.controller.vo.KnowledgeChunkVO;

public interface KnowledgeChunkService {
    IPage<KnowledgeChunkVO> pageQuery(String docId, KnowledgeChunkPageDTO requestParam);
}
