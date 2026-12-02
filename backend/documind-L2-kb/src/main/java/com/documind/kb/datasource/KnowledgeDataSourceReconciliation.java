package com.documind.kb.datasource;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.kb.dao.entity.KnowledgeDataSourceDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.service.impl.KnowledgeDocumentServiceImpl.DocumentGovernanceChanged;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Date;
import java.util.Set;

/** Called inside the transaction which locks the source and commits the scan or withdrawal. */
@Component
@RequiredArgsConstructor
public class KnowledgeDataSourceReconciliation {
    private static final Duration CONFIRM_AFTER = Duration.ofDays(1);
    private final KnowledgeDocumentMapper documents;
    private final KnowledgeBaseMapper bases;
    private final ApplicationEventPublisher events;

    void reconcile(KnowledgeDataSourceDO source, Set<String> discovered, OffsetDateTime now) {
        reconcile(source, discovered, now, false);
    }

    void withdraw(KnowledgeDataSourceDO source, OffsetDateTime now) {
        reconcile(source, Set.of(), now, true);
    }

    private void reconcile(KnowledgeDataSourceDO source, Set<String> discovered, OffsetDateTime now, boolean withdrawn) {
        boolean rolling = !withdrawn && !KnowledgeDataSourceLinks.isCompleteInventory(source.getKind());
        var query = Wrappers.lambdaQuery(KnowledgeDocumentDO.class)
                .eq(KnowledgeDocumentDO::getDataSourceId, source.getId()).eq(KnowledgeDocumentDO::getKbId, source.getKbId())
                .and(status -> {
                    status.eq(KnowledgeDocumentDO::getLifecycleStatus, "active");
                    if (rolling) status.isNotNull(KnowledgeDocumentDO::getMissingSince);
                    if (rolling && !discovered.isEmpty()) {
                        // Recover older automatic feed archives when the item appears again.
                        status.or(legacy -> legacy.eq(KnowledgeDocumentDO::getLifecycleStatus, "archived")
                                .eq(KnowledgeDocumentDO::getUpdatedBy, "system")
                                .isNotNull(KnowledgeDocumentDO::getMissingSince)
                                .in(KnowledgeDocumentDO::getSourceLocation, discovered));
                    }
                });
        var rows = documents.selectList(query.orderByAsc(KnowledgeDocumentDO::getId).last("FOR UPDATE"));
        boolean changedLifecycle = false;
        for (var row : rows) {
            var missing = row.getMissingSince();
            boolean seen = !withdrawn && row.getSourceLocation() != null && discovered.contains(row.getSourceLocation());
            if ((seen || rolling) && missing == null) continue;
            boolean confirm = withdrawn || (!seen && missing != null && !now.isBefore(missing.plus(CONFIRM_AFTER)));
            if (!rolling && !seen && missing != null && !confirm) continue;

            var update = Wrappers.lambdaUpdate(KnowledgeDocumentDO.class)
                    .eq(KnowledgeDocumentDO::getId, row.getId())
                    .set(KnowledgeDocumentDO::getMissingSince, seen || rolling ? null : missing == null ? now : missing)
                    .set(KnowledgeDocumentDO::getUpdateTime, Date.from(now.toInstant()));
            if (rolling && "archived".equals(row.getLifecycleStatus())) {
                update.set(KnowledgeDocumentDO::getLifecycleStatus, "active");
                changedLifecycle = true;
            } else if (!rolling && confirm) {
                update.set(KnowledgeDocumentDO::getLifecycleStatus, "archived")
                        .set(KnowledgeDocumentDO::getUpdatedBy, "system");
                changedLifecycle = true;
            }
            documents.update(update);
        }
        if (changedLifecycle) {
            var base = bases.selectById(source.getKbId());
            if (base != null) events.publishEvent(new DocumentGovernanceChanged(base.getCollectionName()));
        }
    }
}
