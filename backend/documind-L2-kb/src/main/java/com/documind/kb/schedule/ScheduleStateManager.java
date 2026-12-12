package com.documind.kb.schedule;

import cn.hutool.core.util.IdUtil;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.config.KnowledgeScheduleProperties;
import com.documind.kb.dao.entity.*;
import com.documind.kb.dao.mapper.*;
import com.documind.repository.storage.fetcher.RemoteFileFetcher;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;
import java.util.List;
import java.util.Objects;

/** 刷新从下载前开始记账；索引、文件引用、成功摘要和文件回收记录同事务发布。 */
@Component
@RequiredArgsConstructor
public class ScheduleStateManager {
    private final KnowledgeDocumentScheduleMapper scheduleMapper;
    private final KnowledgeDocumentScheduleExecMapper execMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeScheduleProperties properties;
    private final KnowledgeFileCleanupService cleanup;

    @Transactional
    public Started begin(ScheduleLockLease lease) {
        var schedule = lockSchedule(lease);
        if (!owned(schedule, lease, true) || !Integer.valueOf(1).equals(schedule.getEnabled())) return null;
        var document = documentMapper.selectById(schedule.getDocId());
        Date now = new Date();
        var exec = KnowledgeDocumentScheduleExecDO.builder().id(IdUtil.getSnowflakeNextIdStr())
                .scheduleId(schedule.getId()).docId(schedule.getDocId()).kbId(schedule.getKbId())
                .lockToken(lease.lockToken()).status("running").startTime(now)
                .oldFileUrl(document == null ? null : document.getFileUrl())
                .deadline(new Date(now.getTime() + properties.getRunningTimeoutMinutes() * 60_000L)).build();
        execMapper.insert(exec);
        boolean managed = document != null && document.getDataSourceId() != null;
        if (document == null || !Integer.valueOf(1).equals(document.getEnabled())
                || (!managed && !Integer.valueOf(1).equals(document.getScheduleEnabled()))
                || !"url".equalsIgnoreCase(document.getSourceType())) {
            disable(schedule, exec, "skipped", "文档不存在、已禁用或已关闭 URL 同步");
            return null;
        }
        if (!managed) {
            try {
                exec.setNextRunTime(CronScheduleHelper.nextRunTime(document.getScheduleCron(), now));
                if (exec.getNextRunTime() == null) throw new IllegalArgumentException();
                execMapper.updateById(exec);
            } catch (IllegalArgumentException e) {
                disable(schedule, exec, "failed", "Cron 无效或没有下一执行时间");
                return null;
            }
        }
        if ("running".equals(document.getStatus())) {
            markSkippedIfOwned(lease, context(exec, document.getScheduleCron()), "文档正在分块，跳过本次刷新");
            return null;
        }
        return new Started(document, schedule, exec);
    }

    /** 下载完成、上传开始前持久化候选键与内容基线，进程退出也有回收依据。 */
    @Transactional
    public String stage(ScheduleLockLease lease, String execId, String namespace, RemoteFileFetcher.RemoteFetchResult fetched) {
        var exec = requireRunning(lease, execId);
        String key = cleanup.stage(exec.getDocId(), execId, namespace);
        exec.setCandidateUrl(key); exec.setFileName(fetched.fileName()); exec.setFileSize(fetched.size());
        exec.setContentHash(fetched.contentHash()); exec.setEtag(fetched.etag()); exec.setLastModified(fetched.lastModified());
        execMapper.updateById(exec);
        return key;
    }

    @Transactional
    public KnowledgeDocumentScheduleExecDO requireRunning(ScheduleLockLease lease, String execId) {
        var schedule = lockSchedule(lease);
        var exec = execMapper.selectByIdForUpdate(execId);
        if (!owned(schedule, lease, true) || exec == null || !"running".equals(exec.getStatus())
                || !Objects.equals(exec.getLockToken(), lease.lockToken()) || !exec.getDeadline().after(new Date())) {
            throw new ClientException("刷新执行或租约已失效");
        }
        return exec;
    }

    /** 仅由分块发布事务调用，摘要写回失败即回滚整个发布。 */
    @Transactional
    public void publishSuccess(KnowledgeDocumentChunkLogDO task, String candidateUrl) {
        var lease = new ScheduleLockLease(task.getScheduleId(), task.getScheduleToken());
        var exec = requireRunning(lease, task.getId());
        if (!Objects.equals(candidateUrl, exec.getCandidateUrl())) throw new ClientException("候选文件与本次刷新不一致");
        var schedule = lockSchedule(lease);
        cleanup.published(exec.getDocId(), exec.getId(), candidateUrl, exec.getOldFileUrl());
        int updated = scheduleMapper.publishSuccess(
                lease.scheduleId(), lease.lockToken(), new Date(), exec.getStartTime(),
                next(schedule), exec.getEtag(), exec.getLastModified(), exec.getContentHash());
        if (updated != 1) throw new ClientException("刷新成功摘要未能提交");
        finishExec(exec, "success", "文件与索引已完整发布");
    }

    @Transactional
    public boolean markSkippedIfOwned(ScheduleLockLease lease, ScheduleStateContext ctx, RemoteFileFetcher.RemoteFetchResult fetched) {
        return finish(lease, ctx, "skipped", fetched.message(), fetched);
    }
    @Transactional
    public boolean markSkippedIfOwned(ScheduleLockLease lease, ScheduleStateContext ctx, String reason) {
        return finish(lease, ctx, "skipped", reason, null);
    }
    @Transactional
    public boolean markFailedIfOwned(ScheduleLockLease lease, ScheduleStateContext ctx, String reason) {
        return finish(lease, ctx, "failed", reason, null);
    }

    @Transactional
    public void taskFailed(KnowledgeDocumentChunkLogDO task, String reason) {
        var exec = execMapper.selectById(task.getId());
        if (exec != null) markFailedIfOwned(new ScheduleLockLease(task.getScheduleId(), task.getScheduleToken()), context(exec, null), reason);
    }

    private boolean finish(ScheduleLockLease lease, ScheduleStateContext ctx, String status, String reason, RemoteFileFetcher.RemoteFetchResult fetched) {
        var schedule = lockSchedule(lease);
        var exec = ctx.getExecId() == null ? null : execMapper.selectById(ctx.getExecId());
        if (exec != null && !"running".equals(exec.getStatus())) return false;
        if (exec != null && "skipped".equals(status) && !exec.getDeadline().after(new Date())) {
            status="failed"; reason="刷新超时，未应用下载结果"; fetched=null;
        }
        // 失败可释放尚未被他人接管的过期锁；内容基线必须持有有效租约才能更新。
        boolean owned = owned(schedule, lease, !"failed".equals(status));
        if (owned) {
            owned = scheduleMapper.finishRun(
                    lease.scheduleId(), lease.lockToken(), ctx.getStartTime(), next(schedule),
                    status, brief(reason), fetched != null,
                    fetched == null ? null : fetched.etag(),
                    fetched == null ? null : fetched.lastModified(),
                    fetched == null ? null : fetched.contentHash()) == 1;
        }
        if (exec != null) finishExec(exec, owned ? status : "failed", owned ? reason : "租约已失效：" + reason);
        return owned;
    }

    /** 调用方已锁文档；包括尚未生成分块任务的下载阶段。日志按审计保留并结束在途执行。 */
    @Transactional
    public void cancelDocument(String docId) {
        var executions = execMapper.listRunningByDocId(docId);
        for (var exec : executions) {
            markFailedIfOwned(new ScheduleLockLease(exec.getScheduleId(), exec.getLockToken()),
                    context(exec, null), "文档已删除");
        }
    }

    /** 包括尚在下载/上传阶段、未创建分块任务的执行记录。 */
    @Transactional
    public int recoverExpired() {
        var expired = execMapper.listExpiredRunning(new Date(), 200);
        int count = 0;
        for (var exec : expired) {
            // 与任务发布遵守文档 → 调度顺序，防止恢复过程与发布死锁。
            documentMapper.selectByIdForUpdate(exec.getDocId());
            var current = execMapper.selectById(exec.getId());
            if (current != null && "running".equals(current.getStatus()) && !current.getDeadline().after(new Date())) {
                markFailedIfOwned(new ScheduleLockLease(current.getScheduleId(), current.getLockToken()), context(current, null), "刷新超时或进程退出，未重新执行");
                count++;
            }
        }
        return count;
    }

    private void disable(KnowledgeDocumentScheduleDO schedule, KnowledgeDocumentScheduleExecDO exec, String status, String reason) {
        scheduleMapper.disableSchedule(schedule.getId(), status, brief(reason), exec.getStartTime());
        finishExec(exec, status, reason);
    }
    private void finishExec(KnowledgeDocumentScheduleExecDO exec, String status, String reason) {
        exec.setStatus(status); exec.setMessage(brief(reason)); exec.setEndTime(new Date()); execMapper.updateById(exec);
    }
    private KnowledgeDocumentScheduleDO lockSchedule(ScheduleLockLease lease) {
        return scheduleMapper.selectByIdForUpdate(lease.scheduleId());
    }
    private boolean owned(KnowledgeDocumentScheduleDO schedule, ScheduleLockLease lease, boolean unexpired) {
        return schedule != null && Objects.equals(schedule.getLockOwner(),lease.lockToken())
                && (!unexpired || schedule.getLockUntil() != null && schedule.getLockUntil().after(new Date()));
    }
    private Date next(KnowledgeDocumentScheduleDO schedule) {
        try { return Integer.valueOf(1).equals(schedule.getEnabled()) && schedule.getCronExpr() != null
                ? CronScheduleHelper.nextRunTime(schedule.getCronExpr(),new Date()) : null; }
        catch (IllegalArgumentException e) { return null; }
    }
    public static ScheduleStateContext context(KnowledgeDocumentScheduleExecDO exec, String cron) {
        return ScheduleStateContext.builder().execId(exec.getId()).docId(exec.getDocId()).kbId(exec.getKbId())
                .cronExpr(cron).startTime(exec.getStartTime()).nextRunTime(exec.getNextRunTime()).build();
    }
    private String brief(String message) { String safe = KnowledgeLogSanitizer.sanitize(message); return safe == null ? null : safe.substring(0,Math.min(safe.length(),512)); }
    public record Started(KnowledgeDocumentDO document, KnowledgeDocumentScheduleDO schedule, KnowledgeDocumentScheduleExecDO execution) {
        public ScheduleStateContext context() { return ScheduleStateManager.context(execution, schedule.getCronExpr()); }
    }
}
