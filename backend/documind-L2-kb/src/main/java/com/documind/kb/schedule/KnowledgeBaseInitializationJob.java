package com.documind.kb.schedule;

import com.documind.kb.service.impl.KnowledgeBaseInitializer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** 初始化失败/进程退出后按持久记录恢复；复用有界执行器，不阻塞调度线程。 */
@Component
public class KnowledgeBaseInitializationJob {
    private final JdbcTemplate jdbc;
    private final KnowledgeBaseInitializer initializer;
    private final Executor executor;
    public KnowledgeBaseInitializationJob(JdbcTemplate jdbc, KnowledgeBaseInitializer initializer,
            @Qualifier("kbRefreshExecutor") Executor executor) {
        this.jdbc = jdbc; this.initializer = initializer; this.executor = executor;
    }
    @Scheduled(fixedDelay = 60_000)
    public void scan() {
        var ids = jdbc.queryForList("SELECT id FROM t_knowledge_base WHERE deleted=0 AND init_status IN ('initializing','failed') AND next_init_time<=CURRENT_TIMESTAMP ORDER BY next_init_time LIMIT 20", String.class);
        for (String id : ids) {
            try { executor.execute(() -> initializer.initialize(id)); }
            catch (RejectedExecutionException e) { break; } // 未领取，下一次扫描继续。
        }
    }
}
