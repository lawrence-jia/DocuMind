package com.documind.rag.config;

import com.documind.foundation.context.LoginUser;
import com.documind.foundation.context.UserContext;
import org.springframework.context.annotation.*;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import java.util.concurrent.*;

@Configuration(proxyBeanMethods = false)
public class RagExecutionConfiguration {

    /**
     * Propagates {@link UserContext} from the submitting thread into pooled worker threads and
     * restores the previous thread-local value afterwards so reused threads never leak old users.
     */
    private record UserTask(Runnable delegate, LoginUser user) implements Runnable {
        // RejectedExecutionException includes the task description. Keep login data out of logs.
        @Override
        public String toString() {
            return delegate.toString();
        }

        @Override
        public void run() {
            LoginUser previous = UserContext.get();
            if (user == null) UserContext.clear();
            else UserContext.set(user);
            try {
                delegate.run();
            } finally {
                if (previous == null) UserContext.clear();
                else UserContext.set(previous);
            }
        }
    }

    private static TaskDecorator userContextDecorator() {
        return task -> new UserTask(task, UserContext.get());
    }

    public static void removeQueuedTask(ThreadPoolTaskExecutor executor, Runnable work) {
        // Spring enqueues the decorated task. Match the original by identity.
        executor.getThreadPoolExecutor().getQueue().removeIf(task ->
                task == work || (task instanceof UserTask wrapped && wrapped.delegate() == work));
    }

    @Bean("ragChatExecutor")
    public ThreadPoolTaskExecutor chatExecutor(RagChatProperties properties) {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(properties.getMaxConcurrentTasks());
        executor.setMaxPoolSize(properties.getMaxConcurrentTasks());
        executor.setQueueCapacity(properties.getMaxQueuedTasks());
        executor.setThreadNamePrefix("rag-chat-");
        executor.setTaskDecorator(userContextDecorator());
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
        executor.setTaskDecorator(userContextDecorator());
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
        executor.setTaskDecorator(userContextDecorator());
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        return executor;
    }

    @Bean("ragSseExecutor")
    public ThreadPoolTaskExecutor sseExecutor(RagChatProperties properties) {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(properties.getSseWriterThreads());
        executor.setMaxPoolSize(properties.getSseWriterThreads());
        executor.setQueueCapacity(properties.getSseWriterQueueCapacity());
        executor.setThreadNamePrefix("rag-sse-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        return executor;
    }
}
