package com.documind.kb.schedule;

import cn.hutool.core.thread.ThreadFactoryBuilder;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.kb.config.KnowledgeScheduleProperties;
import com.documind.kb.dao.entity.KnowledgeDocumentScheduleDO;
import com.documind.kb.dao.mapper.KnowledgeDocumentScheduleMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 文档调度租约管理：按执行令牌取得、续期和释放。
 * 基于数据库乐观锁字段与心跳续期机制，保证分布式环境下同一时刻只有一个节点调度同一文档
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ScheduleLockManager {

    private final KnowledgeDocumentScheduleMapper scheduleMapper;
    private final KnowledgeScheduleProperties scheduleProperties;

    private final String instancePrefix = resolveInstancePrefix();
    private final ScheduledExecutorService heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(
            ThreadFactoryBuilder.create()
                    .setNamePrefix("kb_schedule_lock_heartbeat_")
                    .setDaemon(true)
                    .build()
    );

    public ScheduleLockLease tryAcquire(String scheduleId, Date now) {
        ScheduleLockLease lease = new ScheduleLockLease(scheduleId, nextLockToken());
        int updated = scheduleMapper.update(
                Wrappers.lambdaUpdate(KnowledgeDocumentScheduleDO.class)
                        .set(KnowledgeDocumentScheduleDO::getLockOwner, lease.lockToken())
                        .set(KnowledgeDocumentScheduleDO::getLockUntil, computeLockUntil())
                        .eq(KnowledgeDocumentScheduleDO::getId, scheduleId)
                        .eq(KnowledgeDocumentScheduleDO::getEnabled, 1)
                        .and(w -> w.isNull(KnowledgeDocumentScheduleDO::getNextRunTime).or().le(KnowledgeDocumentScheduleDO::getNextRunTime, now))
                        .and(w -> w.isNull(KnowledgeDocumentScheduleDO::getLockUntil)
                                .or()
                                .lt(KnowledgeDocumentScheduleDO::getLockUntil, now))
        );
        return updated > 0 ? lease : null;
    }

    public boolean renew(ScheduleLockLease lease) {
        if (lease == null) {
            return false;
        }
        return scheduleMapper.update(
                Wrappers.lambdaUpdate(KnowledgeDocumentScheduleDO.class)
                        .set(KnowledgeDocumentScheduleDO::getLockUntil, computeLockUntil())
                        .eq(KnowledgeDocumentScheduleDO::getId, lease.scheduleId())
                        .eq(KnowledgeDocumentScheduleDO::getLockOwner, lease.lockToken())
                        .gt(KnowledgeDocumentScheduleDO::getLockUntil, new Date())
        ) > 0;
    }

    public boolean release(ScheduleLockLease lease) {
        if (lease == null) {
            return false;
        }
        return scheduleMapper.update(
                Wrappers.lambdaUpdate(KnowledgeDocumentScheduleDO.class)
                        .set(KnowledgeDocumentScheduleDO::getLockOwner, null)
                        .set(KnowledgeDocumentScheduleDO::getLockUntil, null)
                        .eq(KnowledgeDocumentScheduleDO::getId, lease.scheduleId())
                        .eq(KnowledgeDocumentScheduleDO::getLockOwner, lease.lockToken())
        ) > 0;
    }

    public boolean isOwned(ScheduleLockLease lease) {
        if (lease == null) {
            return false;
        }
        Long count = scheduleMapper.selectCount(
                Wrappers.lambdaQuery(KnowledgeDocumentScheduleDO.class)
                        .eq(KnowledgeDocumentScheduleDO::getId, lease.scheduleId())
                        .eq(KnowledgeDocumentScheduleDO::getLockOwner, lease.lockToken())
                        .gt(KnowledgeDocumentScheduleDO::getLockUntil, new Date())
        );
        return count != null && count > 0;
    }

    public ScheduleLockHeartbeat startHeartbeat(ScheduleLockLease lease) {
        return startHeartbeat(lease, new Date(System.currentTimeMillis() + scheduleProperties.getRunningTimeoutMinutes()*60_000L));
    }

    public ScheduleLockHeartbeat startHeartbeat(ScheduleLockLease lease, Date deadline) {
        long intervalSeconds = Math.max(1, scheduleProperties.getLockSeconds() / 3);
        AtomicBoolean owned = new AtomicBoolean(true);
        ScheduledFuture<?> future = heartbeatExecutor.scheduleWithFixedDelay(() -> {
            try {
                if (!deadline.after(new Date()) || !renew(lease)) {
                    owned.set(false);
                    log.warn("调度任务锁续期失败，可能已被其他实例接管: scheduleId={}, token={}",
                            lease.scheduleId(), lease.lockToken());
                }
            } catch (Exception e) {
                owned.set(false);
                log.error("调度任务锁续期异常: scheduleId={}", lease.scheduleId(), e);
            }
        }, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);

        return new ScheduleLockHeartbeat(lease, future, owned);
    }

    private Date computeLockUntil() {
        return new Date(System.currentTimeMillis() + scheduleProperties.getLockSeconds() * 1000);
    }

    private String nextLockToken() {
        return instancePrefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private String resolveInstancePrefix() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "instance";
        }
    }

    @PreDestroy
    public void shutdown() {
        heartbeatExecutor.shutdown();
    }

    public record ScheduleLockHeartbeat(
            ScheduleLockLease lease,
            ScheduledFuture<?> future,
            AtomicBoolean owned
    ) implements AutoCloseable {
        @Override
        public void close() {
            if (future != null) {
                future.cancel(true);
            }
        }
    }
}
