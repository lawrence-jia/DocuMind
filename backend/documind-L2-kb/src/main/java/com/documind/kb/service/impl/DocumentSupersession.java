package com.documind.kb.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;

import java.time.OffsetDateTime;
import java.util.Date;
import java.util.Objects;

/** Explicit replacement of a locked predecessor, as part of the successor's transaction. */
final class DocumentSupersession {
    private DocumentSupersession() {}

    static boolean isPublished(KnowledgeDocumentDO document) {
        return document.getPublishedParseVersion() != null && document.getPublishedParseVersion() > 0;
    }

    static boolean isPublishedActive(KnowledgeDocumentDO document) {
        return isPublished(document) && "active".equals(document.getLifecycleStatus())
                && Integer.valueOf(1).equals(document.getEnabled());
    }

    static String familyOf(KnowledgeDocumentDO document) {
        return Objects.requireNonNullElse(document.getDocFamilyId(), document.getId());
    }

    static void validatePredecessor(KnowledgeDocumentDO predecessor, KnowledgeDocumentDO successor) {
        if (predecessor == null || !Objects.equals(successor.getSupersedesDocId(), predecessor.getId())
                || !successor.getKbId().equals(predecessor.getKbId()) || !isPublishedActive(predecessor))
            throw new ClientException("被取代文档必须是同一知识库中已发布的有效文档");
        if (!familyOf(successor).equals(familyOf(predecessor)))
            throw new ClientException("文档家族必须和被取代文档一致");
    }

    static void validateSuccessor(KnowledgeDocumentDO successor, OffsetDateTime now) {
        if (!Integer.valueOf(1).equals(successor.getEnabled()))
            throw new ClientException("替代文档未启用");
        if (!"active".equals(successor.getLifecycleStatus()))
            throw new ClientException("替代文档的生命周期必须为 active");
        if (successor.getEffectiveTo() != null && !successor.getEffectiveTo().isAfter(now))
            throw new ClientException("替代文档已过期");
    }

    static void releaseScheduledCutoff(KnowledgeDocumentMapper documents, KnowledgeDocumentDO predecessor,
            KnowledgeDocumentDO before, KnowledgeDocumentDO after, String operator, OffsetDateTime now) {
        var previousStart = before.getEffectiveFrom();
        if (predecessor == null || !"active".equals(predecessor.getLifecycleStatus())
                || previousStart == null || !previousStart.isAfter(now) || predecessor.getEffectiveTo() == null
                || !previousStart.isEqual(predecessor.getEffectiveTo())) return;
        if (Objects.equals(before.getSupersedesDocId(), after.getSupersedesDocId())
                && after.getEffectiveFrom() != null && previousStart.isEqual(after.getEffectiveFrom())) return;

        // Only a matching start identifies a legacy scheduled cutoff. Retain any other scheduled handoff.
        var next = documents.selectOne(Wrappers.lambdaQuery(KnowledgeDocumentDO.class)
                .select(KnowledgeDocumentDO::getEffectiveFrom)
                .eq(KnowledgeDocumentDO::getKbId, predecessor.getKbId())
                .eq(KnowledgeDocumentDO::getDocFamilyId, familyOf(predecessor))
                .eq(KnowledgeDocumentDO::getSupersedesDocId, predecessor.getId())
                .ne(KnowledgeDocumentDO::getId, before.getId())
                .eq(KnowledgeDocumentDO::getLifecycleStatus, "active")
                .eq(KnowledgeDocumentDO::getEnabled, 1)
                .gt(KnowledgeDocumentDO::getPublishedParseVersion, 0)
                .gt(KnowledgeDocumentDO::getEffectiveFrom, now)
                .orderByAsc(KnowledgeDocumentDO::getEffectiveFrom).last("LIMIT 1"));
        var end = next == null ? null : next.getEffectiveFrom();
        predecessor.setEffectiveTo(end);
        documents.update(Wrappers.lambdaUpdate(KnowledgeDocumentDO.class)
                .eq(KnowledgeDocumentDO::getId, predecessor.getId())
                .set(KnowledgeDocumentDO::getEffectiveTo, end)
                .set(KnowledgeDocumentDO::getUpdatedBy, operator)
                .set(KnowledgeDocumentDO::getUpdateTime, Date.from(now.toInstant())));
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
