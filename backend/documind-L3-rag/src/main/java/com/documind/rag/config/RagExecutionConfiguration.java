package com.documind.rag.config;

import org.springframework.context.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import java.util.concurrent.*;

@Configuration(proxyBeanMethods = false)
public class RagExecutionConfiguration {
    @Bean("ragChatExecutor")
    public ThreadPoolTaskExecutor chatExecutor(RagChatProperties properties) {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(properties.getMaxConcurrentTasks());
        executor.setMaxPoolSize(properties.getMaxConcurrentTasks());
        executor.setQueueCapacity(properties.getMaxQueuedTasks());
        executor.setThreadNamePrefix("rag-chat-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        return executor;
    }

    @Bean(name = "ragChatDeadlines", destroyMethod = "shutdownNow")
    public ScheduledExecutorService chatDeadlines() {
        var scheduler = new ScheduledThreadPoolExecutor(4, runnable -> {
            var thread = new Thread(runnable, "rag-chat-deadline");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    @Bean("ragRecallExecutor")
    public ThreadPoolTaskExecutor recallExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(8);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("rag-recall-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        return executor;
    }

    @Bean("ragSummaryExecutor")
    public ThreadPoolTaskExecutor summaryExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(64);
        executor.setThreadNamePrefix("rag-summary-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        return executor;
    }
}
