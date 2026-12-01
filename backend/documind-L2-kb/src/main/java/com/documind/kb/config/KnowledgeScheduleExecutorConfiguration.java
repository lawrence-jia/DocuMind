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

    @Bean("kbDocumentEnrichmentExecutor")
    public ThreadPoolTaskExecutor enrichmentExecutor(KnowledgeScheduleProperties properties) {
        return executor("kb-doc-enrichment-", 2, 0, properties);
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
