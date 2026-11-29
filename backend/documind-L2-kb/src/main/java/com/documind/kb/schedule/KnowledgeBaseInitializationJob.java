package com.documind.kb.schedule;

import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.service.impl.KnowledgeBaseInitializer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** 初始化失败/进程退出后按持久记录恢复；复用有界执行器，不阻塞调度线程。 */
@Component
public class KnowledgeBaseInitializationJob {
    private final KnowledgeBaseMapper bases;
    private final KnowledgeBaseInitializer initializer;
    private final Executor executor;
    public KnowledgeBaseInitializationJob(KnowledgeBaseMapper bases, KnowledgeBaseInitializer initializer,
            @Qualifier("kbRefreshExecutor") Executor executor) {
        this.bases = bases; this.initializer = initializer; this.executor = executor;
    }
    @Scheduled(fixedDelay = 60_000)
    public void scan() {
        var ids = bases.selectDueInitialization();
        for (String id : ids) {
            try { executor.execute(() -> initializer.initialize(id)); }
            catch (RejectedExecutionException e) { break; } // 未领取，下一次扫描继续。
        }
    }
}
