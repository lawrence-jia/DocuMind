package com.documind.kb.datasource;

import com.documind.kb.dao.entity.KnowledgeDataSourceDO;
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
        var rows = documents.listForReconcileForUpdate(source.getId(), source.getKbId(), rolling, withdrawn, discovered);
        boolean changedLifecycle = false;
        for (var row : rows) {
            var missing = row.getMissingSince();
            boolean seen = !withdrawn && row.getSourceLocation() != null && discovered.contains(row.getSourceLocation());
            if ((seen || rolling) && missing == null) continue;
            boolean confirm = withdrawn || (!seen && missing != null && !now.isBefore(missing.plus(CONFIRM_AFTER)));
            if (!rolling && !seen && missing != null && !confirm) continue;

            OffsetDateTime nextMissing = seen || rolling ? null : missing == null ? now : missing;
            String nextLifecycle = null;
            String nextUpdatedBy = null;
            if (seen && "archived".equals(row.getLifecycleStatus())) {
                nextLifecycle = "active";
                changedLifecycle = true;
            } else if (!rolling && confirm) {
                nextLifecycle = "archived";
                nextUpdatedBy = "system";
                changedLifecycle = true;
            }
            documents.updateReconcileState(row.getId(), nextMissing, Date.from(now.toInstant()), nextLifecycle, nextUpdatedBy);
        }
        if (changedLifecycle) {
            var base = bases.selectById(source.getKbId());
            if (base != null) events.publishEvent(new DocumentGovernanceChanged(base.getCollectionName()));
        }
    }
}
