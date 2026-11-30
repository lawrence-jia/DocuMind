package com.documind.kb.schedule;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** 独立清理线程，不能被下载/模型占满刷新线程池而饿死。 */
@Slf4j
@Component
public class KnowledgeFileCleanupJob {
    private final KnowledgeFileCleanupService cleanup;
    private final Executor executor;
    public KnowledgeFileCleanupJob(KnowledgeFileCleanupService cleanup, @Qualifier("kbCleanupExecutor") Executor executor) {
        this.cleanup=cleanup; this.executor=executor;
    }
    @Scheduled(fixedDelayString="${rag.kb.schedule.cleanup-scan-delay-ms:60000}")
    public void scan() { request(null); }
    public void request(String docId) {
        try { executor.execute(() -> { if (docId == null) cleanup.cleanDue(); else cleanup.cleanDocument(docId); }); }
        catch (RejectedExecutionException e) { log.warn("清理队列已满，持久任务留待下次扫描"); }
    }
}
