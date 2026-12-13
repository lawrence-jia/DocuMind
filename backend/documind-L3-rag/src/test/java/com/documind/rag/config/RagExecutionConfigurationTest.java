package com.documind.rag.config;

import com.documind.foundation.context.LoginUser;
import com.documind.foundation.context.UserContext;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RagExecutionConfigurationTest {

    @Test
    void recallExecutorPropagatesAndRestoresUserContextAcrossThreadReuse() throws Exception {
        ThreadPoolTaskExecutor executor = new RagExecutionConfiguration().recallExecutor();
        executor.initialize();
        try {
            List<CompletableFuture<String>> futures = new ArrayList<>();
            List<String> expected = new ArrayList<>();
            // 10 sequential users across an 8-thread pool guarantees threads 1 & 2 are reused.
            for (int i = 1; i <= 10; i++) {
                String uid = "U" + i;
                expected.add(uid);
                UserContext.set(LoginUser.builder().userId(uid).username(uid).role("user").build());
                try {
                    CompletableFuture<String> f = new CompletableFuture<>();
                    executor.execute(() -> f.complete(UserContext.getUserId()));
                    futures.add(f);
                    // Wait for first wave to finish on worker threads before submitting reused users.
                    if (i == 8) {
                        for (CompletableFuture<String> prev : futures) {
                            prev.get(5, TimeUnit.SECONDS);
                        }
                    }
                } finally {
                    UserContext.clear();
                }
            }
            for (int i = 0; i < expected.size(); i++) {
                assertEquals(expected.get(i), futures.get(i).get(5, TimeUnit.SECONDS),
                        "task " + (i + 1) + " must observe its own submitting UserContext");
            }
        } finally {
            executor.shutdown();
        }
    }
}
