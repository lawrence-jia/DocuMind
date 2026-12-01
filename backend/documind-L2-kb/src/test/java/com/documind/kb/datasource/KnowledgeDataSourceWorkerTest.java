package com.documind.kb.datasource;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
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
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.Mockito.*;

class KnowledgeDataSourceWorkerTest {
    @Test
    void sourceImportsNewDocumentsAndRefreshesExistingOnesAfterIndividualFailures() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                KnowledgeDataSourceRunDO.class);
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
        var doc = KnowledgeDocumentDO.builder().id("existing").enabled(1).status("completed").build();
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
    }
}
