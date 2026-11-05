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
        var scheduler = new ScheduledThreadPoolExecutor(2, runnable -> {
            var thread = new Thread(runnable, "rag-chat-deadline");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }
}
