package com.documind.kb.datasource;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeDataSourceDO;
import com.documind.kb.dao.entity.KnowledgeDataSourceRunDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.entity.KnowledgeDocumentScheduleDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeDataSourceMapper;
import com.documind.kb.dao.mapper.KnowledgeDataSourceRunMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentScheduleMapper;
import com.documind.kb.schedule.ScheduleLockLease;
import com.documind.kb.schedule.ScheduleLockManager;
import com.documind.kb.schedule.ScheduleRefreshProcessor;
import com.documind.kb.service.KnowledgeDocumentService;
import com.documind.kb.service.impl.KnowledgeDocumentServiceImpl.DocumentGovernanceChanged;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KnowledgeDataSourceWorkerTest {
    @Test
    void sourceImportsNewDocumentsAndRefreshesExistingOnesAfterIndividualFailures() {
        var service = mock(KnowledgeDataSourceService.class);
        var sources = mock(KnowledgeDataSourceMapper.class);
        var runs = mock(KnowledgeDataSourceRunMapper.class);
        var knowledgeBases = mock(KnowledgeBaseMapper.class);
        var documents = mock(KnowledgeDocumentMapper.class);
        var schedules = mock(KnowledgeDocumentScheduleMapper.class);
        var links = mock(KnowledgeDataSourceLinks.class);
        var ingestion = mock(KnowledgeDocumentService.class);
        var locks = mock(ScheduleLockManager.class);
        var refreshes = mock(ScheduleRefreshProcessor.class);
        var worker = new KnowledgeDataSourceWorker(service, sources, runs, knowledgeBases, documents,
                schedules, links, ingestion, locks, refreshes, Runnable::run);

        var source = new KnowledgeDataSourceDO();
        source.setId("source");
        source.setKbId("kb");
        source.setKind("feed");
        source.setAddresses("https://example.org/feed");
        var run = new KnowledgeDataSourceRunDO();
        run.setId("run");
        run.setSourceId("source");
        var doc = KnowledgeDocumentDO.builder().id("existing").enabled(1).status("completed")
                .lifecycleStatus("active").missingSince(OffsetDateTime.now().minusDays(2)).build();
        var schedule = KnowledgeDocumentScheduleDO.builder().id("refresh").build();
        var lease = new ScheduleLockLease("refresh", "owner");
        when(runs.claimQueued(any(), any())).thenReturn(1);
        when(sources.selectById("source")).thenReturn(source);
        when(knowledgeBases.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().id("kb").initStatus("ready").build());
        when(links.fetch("feed", "https://example.org/feed")).thenReturn(List.of(
                "https://example.org/new", "https://example.org/missing",
                "https://example.org/changed", "https://example.org/unchanged"));
        when(documents.findByDataSourceAndLocation(eq("source"), anyString())).thenReturn(null, null, doc, doc);
        doThrow(new ClientException("HTTP 404")).when(ingestion).importFromDataSource("kb", "source",
                "https://example.org/missing");
        when(schedules.findByDocId("existing")).thenReturn(schedule);
        when(locks.tryAcquire(eq("refresh"), any())).thenReturn(lease);
        when(refreshes.process(lease)).thenReturn(new ScheduleRefreshProcessor.Result(true, null),
                new ScheduleRefreshProcessor.Result(false, null));

        worker.execute(run);

        verify(ingestion).importFromDataSource("kb", "source", "https://example.org/new");
        verify(refreshes, times(2)).process(lease);
        verify(service).finish("run", "partial", 1, 1, 1, 1, "第 2 项 HTTP 404");
        verify(service, never()).finish(anyString(), eq("success"), anyInt(), anyInt(), anyInt(),
                anyInt(), nullable(String.class), anySet());
    }

    @Test
    void completeScansMarkMissingClearOnReturnAndArchiveAfterConfirmation() {
        var sources = mock(KnowledgeDataSourceMapper.class);
        var runs = mock(KnowledgeDataSourceRunMapper.class);
        var bases = mock(KnowledgeBaseMapper.class);
        var docs = mock(KnowledgeDocumentMapper.class);
        var events = mock(ApplicationEventPublisher.class);
        var reconciliation = new KnowledgeDataSourceReconciliation(docs, bases, events);
        var service = new KnowledgeDataSourceService(bases, sources, runs, reconciliation);
        var links = mock(KnowledgeDataSourceLinks.class);
        var worker = new KnowledgeDataSourceWorker(service, sources, runs, bases, docs,
                mock(KnowledgeDocumentScheduleMapper.class), links, mock(KnowledgeDocumentService.class),
                mock(ScheduleLockManager.class), mock(ScheduleRefreshProcessor.class), Runnable::run);
        String address = "https://example.org/article";
        var source = new KnowledgeDataSourceDO();
        source.setId("source");
        source.setKbId("kb");
        source.setKind("urls");
        source.setAddresses(address);
        source.setPaused(false);
        source.setIntervalMinutes(60);
        var run = new KnowledgeDataSourceRunDO();
        run.setId("run");
        run.setSourceId("source");
        var doc = KnowledgeDocumentDO.builder().id("doc").sourceLocation(address).lifecycleStatus("active")
                .enabled(1).status("running").build();
        when(sources.selectById("source")).thenReturn(source);
        when(sources.selectByIdForUpdate("source")).thenReturn(source);
        when(runs.claimQueued(any(), any())).thenReturn(1);
        when(runs.finishRun(any(), any(), anyInt(), anyInt(), anyInt(), anyInt(), any())).thenReturn(1);
        when(runs.selectById("run")).thenReturn(run);
        when(bases.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().initStatus("ready")
                .collectionName("space").build());
        when(docs.listForReconcileForUpdate(any(), any(), anyBoolean(), anyBoolean(), anySet())).thenReturn(List.of(doc));
        when(docs.findByDataSourceAndLocation(any(), any())).thenReturn(doc);
        when(links.fetch("urls", address)).thenReturn(List.of(), List.of(), List.of(address), List.of())
                .thenThrow(new ClientException("订阅源暂不可用")).thenReturn(List.of());
        doAnswer(call -> {
            doc.setMissingSince(call.getArgument(1));
            String nextLifecycle = call.getArgument(3);
            if (nextLifecycle != null) doc.setLifecycleStatus(nextLifecycle);
            return 1;
        }).when(docs).updateReconcileState(eq("doc"), any(), any(), any(), any());

        worker.execute(run);
        assertNotNull(doc.getMissingSince());
        assertEquals("active", doc.getLifecycleStatus());
        worker.execute(run);
        verify(docs, times(1)).updateReconcileState(eq("doc"), any(), any(), any(), any());
        verifyNoInteractions(events);

        worker.execute(run);
        assertNull(doc.getMissingSince());
        worker.execute(run);
        assertNotNull(doc.getMissingSince());
        doc.setMissingSince(doc.getMissingSince().minusHours(25));
        worker.execute(run);
        assertEquals("active", doc.getLifecycleStatus());
        verifyNoInteractions(events);
        worker.execute(run);
        assertEquals("archived", doc.getLifecycleStatus());
        verify(events).publishEvent(new DocumentGovernanceChanged("space"));
    }

    @Test
    void rollingFeedClearsOldMarkersAndArchivesOnlyWhenWithdrawn() {
        var docs = mock(KnowledgeDocumentMapper.class);
        var bases = mock(KnowledgeBaseMapper.class);
        var events = mock(ApplicationEventPublisher.class);
        var reconciliation = new KnowledgeDataSourceReconciliation(docs, bases, events);
        var now = OffsetDateTime.parse("2026-12-02T10:00:00Z");
        var source = new KnowledgeDataSourceDO();
        source.setId("source");
        source.setKbId("kb");
        source.setKind("feed");
        var row = KnowledgeDocumentDO.builder().id("doc").lifecycleStatus("active")
                .sourceLocation("https://example.org/old").build();
        when(docs.listForReconcileForUpdate(any(), any(), anyBoolean(), anyBoolean(), anySet())).thenReturn(List.of(row));
        when(bases.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().collectionName("space").build());

        reconciliation.reconcile(source, Set.of(), now.minusDays(2));
        verify(docs, never()).updateReconcileState(any(), any(), any(), any(), any());

        row.setMissingSince(now.minusDays(2));
        reconciliation.reconcile(source, Set.of(), now);
        verify(docs).updateReconcileState(eq("doc"), isNull(), any(), isNull(), isNull());
        verifyNoInteractions(events);

        reconciliation.withdraw(source, now);
        verify(docs).updateReconcileState(eq("doc"), any(), any(), eq("archived"), eq("system"));
        verify(events).publishEvent(new DocumentGovernanceChanged("space"));
    }

    @Test
    void rollingFeedRestoresAnEntryArchivedByAnEarlierMissingScanWhenItReturns() {
        var docs = mock(KnowledgeDocumentMapper.class);
        var bases = mock(KnowledgeBaseMapper.class);
        var events = mock(ApplicationEventPublisher.class);
        var reconciliation = new KnowledgeDataSourceReconciliation(docs, bases, events);
        var now = OffsetDateTime.parse("2026-12-02T10:00:00Z");
        var source = new KnowledgeDataSourceDO();
        source.setId("source");
        source.setKbId("kb");
        source.setKind("feed");
        String address = "https://example.org/returning";
        var row = KnowledgeDocumentDO.builder().id("doc").lifecycleStatus("archived").updatedBy("system")
                .sourceLocation(address).missingSince(now.minusDays(2)).build();
        when(docs.listForReconcileForUpdate(any(), any(), anyBoolean(), anyBoolean(), anySet())).thenReturn(List.of(row));
        when(bases.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().collectionName("space").build());

        reconciliation.reconcile(source, Set.of(address), now);

        verify(docs).updateReconcileState(eq("doc"), isNull(), any(), eq("active"), isNull());
        verify(events).publishEvent(new DocumentGovernanceChanged("space"));
    }
}
