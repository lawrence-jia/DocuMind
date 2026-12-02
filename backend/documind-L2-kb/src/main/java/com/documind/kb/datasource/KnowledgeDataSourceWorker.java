package com.documind.kb.datasource;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeDataSourceDO;
import com.documind.kb.dao.entity.KnowledgeDataSourceRunDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.entity.KnowledgeDocumentScheduleDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeDataSourceMapper;
import com.documind.kb.dao.mapper.KnowledgeDataSourceRunMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentScheduleMapper;
import com.documind.kb.schedule.KnowledgeLogSanitizer;
import com.documind.kb.schedule.ScheduleLockManager;
import com.documind.kb.schedule.ScheduleRefreshProcessor;
import com.documind.kb.service.KnowledgeDocumentService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

@Component
class KnowledgeDataSourceWorker {
    private final KnowledgeDataSourceService service;
    private final KnowledgeDataSourceMapper sources;
    private final KnowledgeDataSourceRunMapper runs;
    private final KnowledgeBaseMapper knowledgeBases;
    private final KnowledgeDocumentMapper documents;
    private final KnowledgeDocumentScheduleMapper schedules;
    private final KnowledgeDataSourceLinks links;
    private final KnowledgeDocumentService ingestion;
    private final ScheduleLockManager locks;
    private final ScheduleRefreshProcessor refreshes;
    private final Executor executor;

    KnowledgeDataSourceWorker(KnowledgeDataSourceService service, KnowledgeDataSourceMapper sources,
            KnowledgeDataSourceRunMapper runs, KnowledgeBaseMapper knowledgeBases,
            KnowledgeDocumentMapper documents, KnowledgeDocumentScheduleMapper schedules,
            KnowledgeDataSourceLinks links, KnowledgeDocumentService ingestion, ScheduleLockManager locks,
            ScheduleRefreshProcessor refreshes, @Qualifier("kbDataSourceExecutor") Executor executor) {
        this.service = service;
        this.sources = sources;
        this.runs = runs;
        this.knowledgeBases = knowledgeBases;
        this.documents = documents;
        this.schedules = schedules;
        this.links = links;
        this.ingestion = ingestion;
        this.locks = locks;
        this.refreshes = refreshes;
        this.executor = executor;
    }

    @Scheduled(fixedDelay = 10_000, initialDelay = 10_000)
    public void scan() {
        runs.expireInterrupted();
        sources.due().forEach(service::queueScheduled);
        var queued = runs.selectPage(new Page<>(1, 5, false), Wrappers.lambdaQuery(KnowledgeDataSourceRunDO.class)
                .eq(KnowledgeDataSourceRunDO::getStatus, "queued")
                .orderByAsc(KnowledgeDataSourceRunDO::getCreateTime, KnowledgeDataSourceRunDO::getId)).getRecords();
        for (var run : queued) {
            try {
                executor.execute(() -> execute(run));
            } catch (RejectedExecutionException busy) {
                break;
            }
        }
    }

    void execute(KnowledgeDataSourceRunDO run) {
        var startedAt = OffsetDateTime.now(ZoneOffset.UTC);
        int claimed = runs.update(Wrappers.lambdaUpdate(KnowledgeDataSourceRunDO.class)
                .eq(KnowledgeDataSourceRunDO::getId, run.getId()).eq(KnowledgeDataSourceRunDO::getStatus, "queued")
                .set(KnowledgeDataSourceRunDO::getStatus, "running")
                .set(KnowledgeDataSourceRunDO::getStartedAt, startedAt));
        if (claimed == 0) return;

        int imported = 0;
        int updated = 0;
        int skipped = 0;
        int failed = 0;
        var messages = new ArrayList<String>();
        Set<String> discovered = null;
        try {
            var source = sources.selectById(run.getSourceId());
            var kb = knowledgeBases.selectById(source.getKbId());
            if (kb == null || !"ready".equals(kb.getInitStatus())) throw new ClientException("知识库不可用");
            var addresses = links.fetch(source.getKind(), source.getAddresses());
            // Track presence across the entire response, including entries beyond this run's refresh limit.
            discovered = Set.copyOf(addresses);
            for (String address : addresses.stream().limit(KnowledgeDataSourceLinks.MAX_LINKS).toList()) {
                requireWithinDeadline(startedAt);
                try {
                    switch (syncDocument(source, address)) {
                        case IMPORTED -> imported++;
                        case UPDATED -> updated++;
                        case SKIPPED -> skipped++;
                    }
                } catch (RuntimeException failure) {
                    failed++;
                    if (messages.size() < 5) messages.add("第 " + (imported + updated + skipped + failed) + " 项 "
                            + describe(failure));
                }
            }
            requireWithinDeadline(startedAt);
        } catch (RuntimeException failure) {
            failed++;
            messages.add(describe(failure));
        }
        String status = failed == 0 ? "success" : imported + updated + skipped == 0 ? "failed" : "partial";
        if (failed == 0) {
            try {
                service.finish(run.getId(), status, imported, updated, skipped, 0, null, discovered);
                return;
            } catch (RuntimeException failure) {
                failed++;
                status = "partial";
                messages.add(describe(failure));
            }
        }
        service.finish(run.getId(), status, imported, updated, skipped, failed,
                messages.isEmpty() ? null : String.join("\n", messages));
    }

    private static void requireWithinDeadline(OffsetDateTime startedAt) {
        if (Thread.currentThread().isInterrupted() || OffsetDateTime.now(ZoneOffset.UTC).isAfter(startedAt.plusMinutes(90))) {
            throw new ClientException("同步超时，剩余文档将在下一次同步时处理");
        }
    }

    private Outcome syncDocument(KnowledgeDataSourceDO source, String address) {
        var document = documents.selectOne(Wrappers.lambdaQuery(KnowledgeDocumentDO.class)
                .eq(KnowledgeDocumentDO::getDataSourceId, source.getId())
                .eq(KnowledgeDocumentDO::getSourceLocation, address));
        if (document == null) {
            ingestion.importFromDataSource(source.getKbId(), source.getId(), address);
            return Outcome.IMPORTED;
        }
        if (!Integer.valueOf(1).equals(document.getEnabled()) || !"active".equals(document.getLifecycleStatus())
                || "running".equals(document.getStatus()) || "finalizing".equals(document.getStatus())) {
            return Outcome.SKIPPED;
        }
        var schedule = schedules.selectOne(Wrappers.lambdaQuery(KnowledgeDocumentScheduleDO.class)
                .eq(KnowledgeDocumentScheduleDO::getDocId, document.getId()));
        if (schedule == null) throw new ClientException("文档的同步记录不可用");
        var lease = locks.tryAcquire(schedule.getId(), new Date());
        if (lease == null) return Outcome.SKIPPED;
        var result = refreshes.process(lease);
        if (result.error() != null) throw new ClientException(result.error());
        return result.updated() ? Outcome.UPDATED : Outcome.SKIPPED;
    }

    private static String describe(RuntimeException failure) {
        String message = KnowledgeLogSanitizer.sanitize(failure.getMessage(), 240);
        return message == null || message.isBlank() ? "同步失败" : message;
    }

    private enum Outcome { IMPORTED, UPDATED, SKIPPED }
}
