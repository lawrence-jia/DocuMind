package com.documind.kb.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.documind.kb.controller.dto.KnowledgeChunkPageDTO;
import com.documind.kb.controller.vo.KnowledgeChunkVO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.service.KnowledgeChunkService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.config.YamlProcessor;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeChunkServiceImpl implements KnowledgeChunkService {


    @Override
    public IPage<KnowledgeChunkVO> pageQuery(String docId, KnowledgeChunkPageDTO requestParam) {
        KnowledgeDocumentDO documentDO = null;
        return null;
    }
}
