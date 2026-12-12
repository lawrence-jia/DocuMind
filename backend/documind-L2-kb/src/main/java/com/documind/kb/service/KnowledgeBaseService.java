package com.documind.kb.service;

import com.documind.foundation.database.PageResult;
import com.documind.kb.controller.dto.KnowledgeBaseCreateDTO;
import com.documind.kb.controller.dto.KnowledgeBasePageDTO;
import com.documind.kb.controller.dto.KnowledgeBaseUpdateDTO;
import com.documind.kb.controller.vo.KnowledgeBaseVO;

public interface KnowledgeBaseService {
    String create(KnowledgeBaseCreateDTO requestParam);

    void rename(String kbId, KnowledgeBaseUpdateDTO requestParam);

    void delete(String kbId);

    KnowledgeBaseVO queryById(String kbId);

    PageResult<KnowledgeBaseVO> pageQuery(KnowledgeBasePageDTO requestParam);
}
