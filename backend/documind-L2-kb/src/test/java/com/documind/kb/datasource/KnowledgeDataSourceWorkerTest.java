package com.documind.kb.datasource;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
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
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KnowledgeDataSourceWorkerTest {
    @BeforeAll
    static void initializeMappings() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, KnowledgeDataSourceRunDO.class);
        TableInfoHelper.initTableInfo(assistant, KnowledgeDataSourceDO.class);
        TableInfoHelper.initTableInfo(assistant, KnowledgeDocumentDO.class);
    }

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
        when(runs.update(any())).thenReturn(1);
        when(sources.selectById("source")).thenReturn(source);
        when(knowledgeBases.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().id("kb").initStatus("ready").build());
        when(links.fetch("feed", "https://example.org/feed")).thenReturn(List.of(
                "https://example.org/new", "https://example.org/missing",
                "https://example.org/changed", "https://example.org/unchanged"));
        when(documents.selectOne(any())).thenReturn(null, null, doc, doc);
        doThrow(new ClientException("HTTP 404")).when(ingestion).importFromDataSource("kb", "source",
                "https://example.org/missing");
        when(schedules.selectOne(any())).thenReturn(schedule);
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
        when(sources.selectOne(any())).thenReturn(source);
        when(runs.update(any())).thenReturn(1);
        when(runs.selectById("run")).thenReturn(run);
        when(bases.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().initStatus("ready")
                .collectionName("space").build());
        when(docs.selectList(any())).thenReturn(List.of(doc));
        when(docs.selectOne(any())).thenReturn(doc);
        when(links.fetch("urls", address)).thenReturn(List.of(), List.of(), List.of(address), List.of())
                .thenThrow(new ClientException("订阅源暂不可用")).thenReturn(List.of());
        doAnswer(call -> {
            LambdaUpdateWrapper<KnowledgeDocumentDO> update = call.getArgument(0);
            var values = update.getParamNameValuePairs();
            if (update.getSqlSet().contains("missing_since="))
                doc.setMissingSince(values.values().stream().filter(OffsetDateTime.class::isInstance)
                        .map(OffsetDateTime.class::cast).findFirst().orElse(null));
            if (update.getSqlSet().contains("lifecycle_status=")) doc.setLifecycleStatus("archived");
            return 1;
        }).when(docs).update(any());

        worker.execute(run);
        assertNotNull(doc.getMissingSince());
        assertEquals("active", doc.getLifecycleStatus());
        worker.execute(run);
        verify(docs, times(1)).update(any());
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
        when(docs.selectList(any())).thenReturn(List.of(row));
        when(bases.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().collectionName("space").build());

        reconciliation.reconcile(source, Set.of(), now.minusDays(2));
        verify(docs, never()).update(any());

        row.setMissingSince(now.minusDays(2));
        reconciliation.reconcile(source, Set.of(), now);
        var update = org.mockito.ArgumentCaptor.<LambdaUpdateWrapper<KnowledgeDocumentDO>>captor();
        verify(docs).update(update.capture());
        assertTrue(update.getValue().getSqlSet().contains("missing_since="));
        assertTrue(update.getValue().getParamNameValuePairs().containsValue(null));
        assertFalse(update.getValue().getSqlSet().contains("lifecycle_status="));
        verifyNoInteractions(events);

        reconciliation.withdraw(source, now);
        verify(docs, times(2)).update(update.capture());
        assertTrue(update.getValue().getSqlSet().contains("lifecycle_status="));
        assertTrue(update.getValue().getParamNameValuePairs().containsValue("archived"));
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
        when(docs.selectList(any())).thenReturn(List.of(row));
        when(bases.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().collectionName("space").build());

        reconciliation.reconcile(source, Set.of(address), now);

        var update = org.mockito.ArgumentCaptor.<LambdaUpdateWrapper<KnowledgeDocumentDO>>captor();
        verify(docs).update(update.capture());
        assertTrue(update.getValue().getSqlSet().contains("lifecycle_status="));
        assertTrue(update.getValue().getParamNameValuePairs().containsValue("active"));
        assertTrue(update.getValue().getParamNameValuePairs().containsValue(null));
        verify(events).publishEvent(new DocumentGovernanceChanged("space"));
    }
}
