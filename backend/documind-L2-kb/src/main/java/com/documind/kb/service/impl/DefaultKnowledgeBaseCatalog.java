package com.documind.kb.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.service.KnowledgeBaseCatalog;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
@RequiredArgsConstructor
public class DefaultKnowledgeBaseCatalog implements KnowledgeBaseCatalog {
    private final KnowledgeBaseMapper bases;

    @Override public List<Scope> listReady() {
        // @TableLogic 自动排除软删除；初始化未完成的库不能成为问答来源。
        return bases.selectList(Wrappers.lambdaQuery(KnowledgeBaseDO.class)
                .eq(KnowledgeBaseDO::getInitStatus, "ready")
                .orderByAsc(KnowledgeBaseDO::getName)).stream().map(this::scope).toList();
    }

    @Override public Scope requireReady(String kbId) {
        if (kbId == null || kbId.isBlank()) throw new ClientException("请选择知识库");
        var kb = bases.selectById(kbId);
        if (kb == null || !"ready".equals(kb.getInitStatus())) throw new ClientException("知识库不存在或尚未初始化完成");
        return scope(kb);
    }

    private Scope scope(KnowledgeBaseDO kb) {
        return new Scope(kb.getId(), kb.getName(), kb.getCollectionName(), kb.getEmbeddingModel(),!Boolean.FALSE.equals(kb.getVectorEnabled()),!Boolean.FALSE.equals(kb.getKeywordEnabled()));
    }
}
