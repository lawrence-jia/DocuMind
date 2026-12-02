package com.documind.kb.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;

import java.time.OffsetDateTime;
import java.util.Date;

/** Explicit replacement of a locked predecessor, as part of the successor's transaction. */
final class DocumentSupersession {
    private DocumentSupersession() {}

    static void validateSuccessor(KnowledgeDocumentDO successor, OffsetDateTime now) {
        if (!Integer.valueOf(1).equals(successor.getEnabled()))
            throw new ClientException("替代文档未启用");
        if (!"active".equals(successor.getLifecycleStatus()))
            throw new ClientException("替代文档的生命周期必须为 active");
        if (successor.getEffectiveTo() != null && !successor.getEffectiveTo().isAfter(now))
            throw new ClientException("替代文档已过期");
    }

    static void handoff(KnowledgeDocumentMapper documents, KnowledgeDocumentDO predecessor,
            KnowledgeDocumentDO successor, String operator, OffsetDateTime now) {
        var start = successor.getEffectiveFrom();
        boolean scheduled = start != null && start.isAfter(now);
        if (scheduled && predecessor.getEffectiveTo() != null && !predecessor.getEffectiveTo().isAfter(start))
            return;
        if (scheduled && predecessor.getEffectiveFrom() != null && !predecessor.getEffectiveFrom().isBefore(start))
            throw new ClientException("替代文档的生效时间必须晚于被取代文档的生效开始时间");

        var update = Wrappers.lambdaUpdate(KnowledgeDocumentDO.class)
                .eq(KnowledgeDocumentDO::getId, predecessor.getId())
                .set(KnowledgeDocumentDO::getUpdatedBy, operator)
                .set(KnowledgeDocumentDO::getUpdateTime, Date.from(now.toInstant()));
        if (scheduled) update.set(KnowledgeDocumentDO::getEffectiveTo, start);
        else update.set(KnowledgeDocumentDO::getLifecycleStatus, "superseded");
        documents.update(update);
    }
}
