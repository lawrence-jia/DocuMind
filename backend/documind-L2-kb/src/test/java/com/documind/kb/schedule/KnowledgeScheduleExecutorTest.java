package com.documind.kb.schedule;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.documind.kb.config.*;
import com.documind.kb.dao.entity.KnowledgeDocumentScheduleDO;
import com.documind.kb.dao.mapper.KnowledgeDocumentScheduleMapper;
import com.documind.kb.service.impl.KnowledgeDocumentTaskService;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class KnowledgeScheduleExecutorTest {
    @Test void queueIsBoundedAndShutdownInterruptsRunningAndDiscardsQueuedWork() throws Exception {
        var props=new KnowledgeScheduleProperties(); props.setRefreshWorkers(1); props.setRefreshQueueCapacity(1); props.setShutdownWaitSeconds(2);
        var executor=new KnowledgeScheduleExecutorConfiguration().refreshExecutor(props); executor.initialize();
        var entered=new CountDownLatch(1); var interrupted=new CountDownLatch(1); var queuedRan=new AtomicBoolean();
        try {
            executor.execute(() -> { entered.countDown(); try { new CountDownLatch(1).await(); }
                catch(InterruptedException e) { interrupted.countDown(); Thread.currentThread().interrupt(); } });
            assertTrue(entered.await(5,TimeUnit.SECONDS)); executor.execute(() -> queuedRan.set(true));
            assertThrows(RejectedExecutionException.class,() -> executor.execute(() -> fail("must reject")));
        } finally { executor.shutdown(); }
        assertTrue(interrupted.await(5,TimeUnit.SECONDS)); assertFalse(queuedRan.get());
    }
    @Test void scanDoesNotAcquireLeaseUntilWorkerActuallyStarts() {
        var mapper=mock(KnowledgeDocumentScheduleMapper.class); var locks=mock(ScheduleLockManager.class);
        var processor=mock(ScheduleRefreshProcessor.class); var tasks=mock(KnowledgeDocumentTaskService.class);
        var states=mock(ScheduleStateManager.class); List<Runnable> queue=new ArrayList<>();
        var page = new Page<KnowledgeDocumentScheduleDO>();
        page.setRecords(List.of(KnowledgeDocumentScheduleDO.builder().id("schedule").build()));
        when(mapper.selectPage(any(), any())).thenReturn(page);
        var job=new KnowledgeDocumentScheduleJob(mapper,new KnowledgeScheduleProperties(),locks,processor,tasks,states,queue::add);
        job.scan(); verifyNoInteractions(locks,processor); assertEquals(1,queue.size());
        var lease=new ScheduleLockLease("schedule","owner"); when(locks.tryAcquire(eq("schedule"),any())).thenReturn(lease);
        queue.get(0).run(); verify(processor).process(lease);
    }
    @Test void queueRejectionDoesNotCreateLeaseOrExecution() {
        var mapper=mock(KnowledgeDocumentScheduleMapper.class); var locks=mock(ScheduleLockManager.class);
        var processor=mock(ScheduleRefreshProcessor.class); var tasks=mock(KnowledgeDocumentTaskService.class); var states=mock(ScheduleStateManager.class);
        var page = new Page<KnowledgeDocumentScheduleDO>();
        page.setRecords(List.of(KnowledgeDocumentScheduleDO.builder().id("schedule").build()));
        when(mapper.selectPage(any(), any())).thenReturn(page);
        var job=new KnowledgeDocumentScheduleJob(mapper,new KnowledgeScheduleProperties(),locks,processor,tasks,states,
                command -> { throw new RejectedExecutionException(); });
        assertDoesNotThrow(job::scan); verifyNoInteractions(locks,processor,states,tasks);
    }
    @Test void watchdogRecoversPreTaskExecutionsAndInterruptsLocalWork() {
        var tasks=mock(KnowledgeDocumentTaskService.class); var states=mock(ScheduleStateManager.class);
        var processor=mock(ScheduleRefreshProcessor.class);
        var job=new KnowledgeDocumentScheduleJob(mock(KnowledgeDocumentScheduleMapper.class),new KnowledgeScheduleProperties(),mock(ScheduleLockManager.class),processor,tasks,states,Runnable::run);
        job.recoverStuckRunningDocuments(); verify(tasks).recoverExpired(); verify(states).recoverExpired(); verify(processor).interruptExpired();
    }
    @Test void failedRecoveryStillInterruptsExpiredIO() {
        var tasks=mock(KnowledgeDocumentTaskService.class); var processor=mock(ScheduleRefreshProcessor.class);
        when(tasks.recoverExpired()).thenThrow(new IllegalStateException("database unavailable"));
        var job=new KnowledgeDocumentScheduleJob(mock(KnowledgeDocumentScheduleMapper.class),new KnowledgeScheduleProperties(),mock(ScheduleLockManager.class),processor,tasks,mock(ScheduleStateManager.class),Runnable::run);
        assertThrows(IllegalStateException.class,job::recoverStuckRunningDocuments); verify(processor).interruptExpired();
    }
}
