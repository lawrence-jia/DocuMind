package com.documind.kb.service.impl;

import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.enums.DocumentStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;

/**
 * 文档检索可见性的总开关，不承担分块、向量计算或索引回收。
 *
 * <p>Chunk.enabled 是管理员对单块的个人选择。文档禁用后再启用不能覆盖这些选择，
 * 所以这里只修改文档，不再批量写 Chunk.enabled。向量保留，可见性由统一检索查询判定。
 * 无网络调用，数据库短事务即可完成；模型不可用不影响启停。
 */
@Service
@RequiredArgsConstructor
public class KnowledgeDocumentAvailabilityService {
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeDocumentScheduleService documentScheduleService;

    @Transactional(rollbackFor = Exception.class)
    public void setEnabled(String docId, boolean enabled) {
        // 与人工 Chunk 维护保持相同的锁顺序，防止计算完成后的状态复查与这里的更新交错。
        KnowledgeDocumentDO document = documentMapper.selectByIdForUpdate(docId);
        if (document == null) throw new ClientException("文档不存在");
        if (DocumentStatus.RUNNING.getCode().equals(document.getStatus())
                || DocumentStatus.FINALIZING.getCode().equals(document.getStatus())) {
            throw new ClientException("文档正在分块处理中，请处理结束后再切换启停状态");
        }
        KnowledgeBaseDO kb = knowledgeBaseMapper.lockById(document.getKbId());
        if (kb == null) throw new ClientException("知识库不存在");

        int target = enabled ? 1 : 0;
        if (Objects.equals(document.getEnabled(), target)) return;
        int updated = documentMapper.updateEnabled(docId, target, UserContext.getUsername());
        if (updated != 1) throw new ClientException("文档状态已变化，请刷新后重试");
        KnowledgeDocumentDO after = cn.hutool.core.bean.BeanUtil.copyProperties(document, KnowledgeDocumentDO.class);
        after.setEnabled(target);
        documentScheduleService.sync(document, after);
    }
}
