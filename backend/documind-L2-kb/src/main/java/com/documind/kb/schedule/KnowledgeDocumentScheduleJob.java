package com.documind.kb.schedule;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.documind.kb.config.KnowledgeScheduleProperties;
import com.documind.kb.service.impl.KnowledgeDocumentTaskService;
import com.documind.kb.dao.entity.KnowledgeDocumentScheduleDO;
import com.documind.kb.dao.mapper.KnowledgeDocumentScheduleMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Qualifier;

import java.util.Date;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 知识库文档定时刷新调度：有界提交，开始执行时获取租约。
 * 1. 扫描到期且未加锁的定时拉取任务
 * 2. 具备卡死自愈恢复机制（将超时处于 RUNNING 状态的文档重置为 FAILED）
 */
@Slf4j
@Component
public class KnowledgeDocumentScheduleJob {

    private final KnowledgeDocumentScheduleMapper scheduleMapper;
    private final KnowledgeScheduleProperties scheduleProperties;
    private final ScheduleLockManager lockManager;
    private final ScheduleRefreshProcessor scheduleRefreshProcessor;
    private final KnowledgeDocumentTaskService taskService;

    private final ScheduleStateManager stateManager;
    private final Executor asyncExecutor;

    public KnowledgeDocumentScheduleJob(KnowledgeDocumentScheduleMapper scheduleMapper, KnowledgeScheduleProperties properties,
            ScheduleLockManager lockManager, ScheduleRefreshProcessor processor, KnowledgeDocumentTaskService tasks,
            ScheduleStateManager stateManager, @Qualifier("kbRefreshExecutor") Executor executor) {
        this.scheduleMapper=scheduleMapper; this.scheduleProperties=properties; this.lockManager=lockManager;
        this.scheduleRefreshProcessor=processor; this.taskService=tasks; this.stateManager=stateManager; this.asyncExecutor=executor;
    }

    /**
     * 恢复长时间卡在 RUNNING 状态的文档（进程崩溃等异常场景）
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    public void recoverStuckRunningDocuments() {
        try {
            int recovered = taskService.recoverExpired() + stateManager.recoverExpired();
            if (recovered > 0) log.warn("已结束 {} 个超时任务/刷新，未重新执行", recovered);
        } finally { scheduleRefreshProcessor.interruptExpired(); }
    }

    /**
     * 扫描到期的定时拉取任务
     */
    @Scheduled(fixedDelayString = "${rag.kb.schedule.scan-delay-ms:10000}")
    public void scan() {
        Date now = new Date();
        List<KnowledgeDocumentScheduleDO> schedules = scheduleMapper.selectPage(
                new Page<>(1, Math.max(scheduleProperties.getBatchSize(), 1), false),
                new LambdaQueryWrapper<KnowledgeDocumentScheduleDO>()
                        .eq(KnowledgeDocumentScheduleDO::getEnabled, 1)
                        .isNotNull(KnowledgeDocumentScheduleDO::getCronExpr)
                        .and(wrapper -> wrapper.isNull(KnowledgeDocumentScheduleDO::getNextRunTime)
                                .or()
                                .le(KnowledgeDocumentScheduleDO::getNextRunTime, now))
                        .and(wrapper -> wrapper.isNull(KnowledgeDocumentScheduleDO::getLockUntil)
                                .or()
                                .lt(KnowledgeDocumentScheduleDO::getLockUntil, now))
                        .orderByAsc(KnowledgeDocumentScheduleDO::getNextRunTime)
        ).getRecords();

        if (schedules == null || schedules.isEmpty()) {
            return;
        }

        for (KnowledgeDocumentScheduleDO schedule : schedules) {
            if (schedule == null || schedule.getId() == null) {
                continue;
            }
            try {
                // 排队阶段不占租约；真正开始工作时再判断是否仍到期，重复排队也不会提前刷新。
                asyncExecutor.execute(() -> {
                    ScheduleLockLease lease = lockManager.tryAcquire(schedule.getId(), new Date());
                    if (lease != null) scheduleRefreshProcessor.process(lease);
                });
            } catch (RejectedExecutionException e) {
                log.warn("刷新队列已满，本轮停止提交；尚未开始的调度保留待扫描");
                break;
            }
        }
    }
}
