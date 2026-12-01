package com.documind.kb.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
public class KnowledgeScheduleExecutorConfiguration {
    @Bean("kbRefreshExecutor")
    public ThreadPoolTaskExecutor refreshExecutor(KnowledgeScheduleProperties properties) {
        return executor(
                "kb-refresh-",
                properties.getRefreshWorkers(),
                properties.getRefreshQueueCapacity(),
                properties);
    }

    @Bean("kbDataSourceExecutor")
    public ThreadPoolTaskExecutor dataSourceExecutor(KnowledgeScheduleProperties properties) {
        return executor("kb-data-source-", 1, 0, properties);
    }

    @Bean("kbCleanupExecutor")
    public ThreadPoolTaskExecutor cleanupExecutor(KnowledgeScheduleProperties properties) {
        return executor("kb-cleanup-", 1, 1, properties);
    }

    /** 图谱网络调用独立于刷新/清理线程；队列满时拒绝，不在业务线程执行。 */
    @Bean("kbGraphSyncExecutor")
    public ThreadPoolTaskExecutor graphSyncExecutor(KnowledgeScheduleProperties properties) {
        // 单进程内顺序执行文档重建/删除；不承诺跨实例或远端抽取队列的顺序。
        return executor("kb-graph-sync-", 1, 128, properties);
    }

    @Bean("kbDocumentEnrichmentExecutor")
    public ThreadPoolTaskExecutor enrichmentExecutor(KnowledgeScheduleProperties properties) {
        return executor("kb-doc-enrichment-", 2, 0, properties);
    }

    @Bean("kbWikiExecutor")
    public ThreadPoolTaskExecutor wikiExecutor(KnowledgeScheduleProperties properties) {
        return executor("kb-wiki-", 1, 0, properties);
    }

    private ThreadPoolTaskExecutor executor(
            String prefix, int workers, int capacity, KnowledgeScheduleProperties properties) {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(workers);
        executor.setMaxPoolSize(workers);
        executor.setQueueCapacity(capacity);
        executor.setThreadNamePrefix(prefix);
        // 停止接收新任务、打断在途 I/O，再等待退出；不把剩余队列带入下一轮执行。
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setAwaitTerminationSeconds(properties.getShutdownWaitSeconds());
        return executor;
    }
}
