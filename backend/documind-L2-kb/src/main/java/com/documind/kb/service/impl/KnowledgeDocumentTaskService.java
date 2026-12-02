package com.documind.kb.service.impl;

import cn.hutool.core.util.IdUtil;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.config.KnowledgeScheduleProperties;
import com.documind.kb.dao.entity.KnowledgeDocumentChunkLogDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.entity.KnowledgeDocumentScheduleDO;
import com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentScheduleMapper;
import com.documind.kb.mq.event.KnowledgeDocumentChunkEvent;
import com.documind.kb.schedule.ScheduleLockLease;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;
import java.util.List;
import java.util.Objects;

/**
 * 一次提交对应一条持久任务记录（复用分块日志），只允许 pending → running → success/failed。
 * 所有状态转换先锁文档；截止时间从提交时计算，超时直接失败，不自动重新执行。
 */
@Service
@RequiredArgsConstructor
@Transactional(rollbackFor = Exception.class)
public class KnowledgeDocumentTaskService {
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeDocumentChunkLogMapper taskMapper;
    private final KnowledgeDocumentScheduleMapper scheduleMapper;
    private final KnowledgeScheduleProperties properties;
    private final com.documind.kb.dao.mapper.KnowledgeBaseMapper knowledgeBaseMapper;
    private final com.documind.kb.schedule.ScheduleStateManager scheduleStates;
    private final com.documind.kb.ingestion.IngestionStages stages;

    public KnowledgeDocumentChunkEvent prepare(String docId, String operator) {
        KnowledgeDocumentDO document = documentMapper.selectById(docId);
        if (document == null) throw new ClientException("文档不存在");
        return prepare(document, operator);
    }

    public KnowledgeDocumentChunkEvent prepare(KnowledgeDocumentDO document, String operator) {
        return KnowledgeDocumentChunkEvent.builder()
                .docId(document.getId())
                .kbId(document.getKbId())
                .taskId(IdUtil.getSnowflakeNextIdStr())
                .taskVersion(Objects.requireNonNullElse(document.getChunkVersion(), 0L) + 1)
                .operator(operator)
                .build();
    }

    public void accept(KnowledgeDocumentChunkEvent event) {
        accept(event, null);
    }

    public void accept(KnowledgeDocumentChunkEvent event, ScheduleLockLease lease) {
        KnowledgeDocumentDO document = lockDocument(event.getDocId());
        if (document == null || !Integer.valueOf(1).equals(document.getEnabled())) {
            throw new ClientException("文档不存在或未启用");
        }
        if (("running".equals(document.getStatus()) || "finalizing".equals(document.getStatus())))
            throw new ClientException("文档正在分块处理中");
        // 与模型切换共用知识库锁；开始任务后不能再切换模型。
        if (knowledgeBaseMapper.selectOne(
                        Wrappers.lambdaQuery(com.documind.kb.dao.entity.KnowledgeBaseDO.class)
                                .eq(
                                        com.documind.kb.dao.entity.KnowledgeBaseDO::getId,
                                        document.getKbId())
                                .last("FOR UPDATE"))
                == null) {
            throw new ClientException("知识库不存在");
        }
        if (!Objects.equals(event.getKbId(), document.getKbId())
                || event.getTaskVersion()
                        != Objects.requireNonNullElse(document.getChunkVersion(), 0L) + 1) {
            throw new ClientException("文档已变化，请重新提交任务");
        }
        com.documind.kb.dao.entity.KnowledgeDocumentScheduleExecDO refresh = null;
        if (lease != null) refresh = scheduleStates.requireRunning(lease, event.getTaskId());
        Date now = new Date();
        var task =
                KnowledgeDocumentChunkLogDO.builder()
                        .id(event.getTaskId())
                        .docId(document.getId())
                        .taskVersion(event.getTaskVersion())
                        .status("pending")
                        .reprocessStage(event.getReprocessStage())
                        .processMode(document.getProcessMode())
                        .chunkStrategy(document.getChunkStrategy())
                        .chunkCount(0)
                        .startTime(now)
                        .deadline(
                                new Date(
                                        now.getTime()
                                                + Math.max(
                                                                1L,
                                                                properties
                                                                        .getRunningTimeoutMinutes())
                                                        * 60_000))
                        .scheduleId(lease == null ? null : lease.scheduleId())
                        .scheduleToken(lease == null ? null : lease.lockToken())
                        .build();
        if (refresh != null && refresh.getDeadline().before(task.getDeadline()))
            task.setDeadline(refresh.getDeadline());
        taskMapper.insert(task);
        documentMapper.update(
                Wrappers.lambdaUpdate(KnowledgeDocumentDO.class)
                        .eq(KnowledgeDocumentDO::getId, document.getId())
                        .set(KnowledgeDocumentDO::getChunkTaskId, task.getId())
                        .set(KnowledgeDocumentDO::getChunkVersion, task.getTaskVersion())
                        .set(KnowledgeDocumentDO::getStatus, "running")
                        .set(KnowledgeDocumentDO::getProcessingStage, "queued")
                        .set(KnowledgeDocumentDO::getPendingSubtasksCount, 0)
                        .set(KnowledgeDocumentDO::getUpdatedBy, event.getOperator())
                        .set(KnowledgeDocumentDO::getUpdateTime, now));
    }

    /** 重复消息、终态或过期任务直接跳过，只有第一个消费者能领取。 */
    public Claim claim(KnowledgeDocumentChunkEvent event) {
        // 旧版本消息没有任务身份，不能把它解释成“再启动一次新任务”。
        if (event.getTaskId() == null || event.getTaskVersion() == null) return null;
        KnowledgeDocumentDO document = lockDocument(event.getDocId());
        KnowledgeDocumentChunkLogDO task = taskMapper.selectById(event.getTaskId());
        if (task == null
                || !current(document, task)
                || !Objects.equals(task.getTaskVersion(), event.getTaskVersion())
                || !Objects.equals(document.getKbId(), event.getKbId())
                || !"pending".equals(task.getStatus())) return null;
        if (!task.getDeadline().after(new Date())) {
            failLocked(document, task, "任务已超时");
            return null;
        }
        if (task.getScheduleId() != null && !Boolean.TRUE.equals(task.getSourcePublished())) {
            requireSchedule(task.getScheduleId(), task.getScheduleToken());
            scheduleStates.requireRunning(
                    new com.documind.kb.schedule.ScheduleLockLease(
                            task.getScheduleId(), task.getScheduleToken()),
                    task.getId());
        }
        task.setStatus("running");
        task.setStartTime(new Date());
        taskMapper.updateById(task);
        return new Claim(document, task);
    }

    /** 最终发布也必须复查身份、版本、截止时间；仅加行锁不能阻止旧任务覆盖新结果。 */
    public KnowledgeDocumentDO requireRunning(KnowledgeDocumentChunkLogDO expected) {
        KnowledgeDocumentDO document = lockDocument(expected.getDocId());
        KnowledgeDocumentChunkLogDO task = taskMapper.selectById(expected.getId());
        if (task == null
                || !current(document, task)
                || !"running".equals(task.getStatus())
                || !Objects.equals(task.getTaskVersion(), expected.getTaskVersion())
                || !task.getDeadline().after(new Date())) {
            throw new ClientException("分块任务已失效，结果未发布");
        }
        if (task.getScheduleId() != null && !Boolean.TRUE.equals(task.getSourcePublished())) {
            requireSchedule(task.getScheduleId(), task.getScheduleToken());
            scheduleStates.requireRunning(
                    new com.documind.kb.schedule.ScheduleLockLease(
                            task.getScheduleId(), task.getScheduleToken()),
                    task.getId());
        }
        return document;
    }

    public boolean fail(KnowledgeDocumentChunkEvent event, String reason) {
        return fail(event, reason, null);
    }

    public boolean fail(
            KnowledgeDocumentChunkEvent event,
            String reason,
            KnowledgeDocumentChunkLogDO progress) {
        KnowledgeDocumentDO document = lockDocument(event.getDocId());
        KnowledgeDocumentChunkLogDO task = taskMapper.selectById(event.getTaskId());
        if (task == null
                || !Objects.equals(task.getTaskVersion(), event.getTaskVersion())
                || !Objects.equals(task.getDocId(), event.getDocId())) return false;
        // 提交回执丢失时，以持久终态为准，不把已成功发布的结果再标为失败。
        if ("success".equals(task.getStatus())) return true;
        if (active(task)) {
            if (progress != null
                    && Objects.equals(task.getId(), progress.getId())
                    && Objects.equals(task.getTaskVersion(), progress.getTaskVersion())) {
                saveProgress(progress);
            }
            failLocked(document, task, reason);
        }
        return false;
    }

    /** 阶段开始时保存上一阶段耗时；进程失联时也能定位正在执行的阶段。 */
    public void recordProgress(KnowledgeDocumentChunkLogDO progress) {
        requireRunning(progress);
        saveProgress(progress);
        if ("extract".equals(progress.getStage()) || "chunk".equals(progress.getStage()))
            stages.record(progress, progress.getStage(), "running", java.util.Map.of(), null);
    }

    public void finishPreparationStage(
            KnowledgeDocumentChunkLogDO task, java.util.Map<String, Object> details) {
        stages.record(task, task.getStage(), "done", details, null);
    }

    private void saveProgress(KnowledgeDocumentChunkLogDO progress) {
        taskMapper.update(
                Wrappers.lambdaUpdate(KnowledgeDocumentChunkLogDO.class)
                        .eq(KnowledgeDocumentChunkLogDO::getId, progress.getId())
                        .set(KnowledgeDocumentChunkLogDO::getStage, progress.getStage())
                        .set(KnowledgeDocumentChunkLogDO::getChunkCount, progress.getChunkCount())
                        .set(
                                progress.getChunkingDiagnostics() != null,
                                KnowledgeDocumentChunkLogDO::getChunkingDiagnostics,
                                progress.getChunkingDiagnostics(),
                                "typeHandler=com.documind.foundation.database.JsonbTypeHandler")
                        .set(
                                KnowledgeDocumentChunkLogDO::getExtractDuration,
                                progress.getExtractDuration())
                        .set(
                                KnowledgeDocumentChunkLogDO::getChunkDuration,
                                progress.getChunkDuration())
                        .set(
                                KnowledgeDocumentChunkLogDO::getEmbedDuration,
                                progress.getEmbedDuration())
                        .set(
                                KnowledgeDocumentChunkLogDO::getPersistDuration,
                                progress.getPersistDuration()));
    }

    public void cancel(String docId, String reason) {
        cancelAttempt(docId, null, reason);
    }

    public void cancelAttempt(String docId, Long expectedVersion, String reason) {
        KnowledgeDocumentDO document = lockDocument(docId);
        if (document == null) throw new ClientException("文档不存在");
        if (expectedVersion != null && !Objects.equals(expectedVersion, document.getChunkVersion()))
            throw new ClientException("文档已开始新一轮处理，请刷新后操作");
        if (document.getChunkTaskId() == null) return;
        var task = taskMapper.selectById(document.getChunkTaskId());
        if (task != null && active(task) && current(document, task))
            stopLocked(document, task, "cancelled", reason);
    }

    /** 条件在持有文档锁后重新判断，不能按先前查出的 docId 批量重置一轮新任务。 */
    public int recoverExpired() {
        List<KnowledgeDocumentChunkLogDO> candidates =
                taskMapper.selectList(
                        Wrappers.lambdaQuery(KnowledgeDocumentChunkLogDO.class)
                                .in(KnowledgeDocumentChunkLogDO::getStatus, "pending", "running")
                                .le(KnowledgeDocumentChunkLogDO::getDeadline, new Date())
                                .orderByAsc(KnowledgeDocumentChunkLogDO::getDocId)
                                .last("LIMIT 200"));
        int recovered = 0;
        for (var candidate : candidates) {
            var document = lockDocument(candidate.getDocId());
            var task = taskMapper.selectById(candidate.getId());
            if (task != null && active(task) && !task.getDeadline().after(new Date())) {
                failLocked(document, task, "任务超时或执行进程退出，未自动重试");
                recovered++;
            }
        }
        return recovered;
    }

    /** URL refresh lease protects source publication, not long-running per-image model calls. */
    public void publishSource(KnowledgeDocumentChunkLogDO task, KnowledgeDocumentDO prepared) {
        requireRunning(task);
        if (task.getScheduleId() != null && !Boolean.TRUE.equals(task.getSourcePublished()))
            scheduleStates.publishSuccess(task, prepared.getFileUrl());
        taskMapper.update(
                Wrappers.lambdaUpdate(KnowledgeDocumentChunkLogDO.class)
                        .eq(KnowledgeDocumentChunkLogDO::getId, task.getId())
                        .set(KnowledgeDocumentChunkLogDO::getSourcePublished, true));
        task.setSourcePublished(true);
    }

    private void failLocked(
            KnowledgeDocumentDO document, KnowledgeDocumentChunkLogDO task, String reason) {
        stopLocked(document, task, "failed", reason);
    }

    private void stopLocked(
            KnowledgeDocumentDO document,
            KnowledgeDocumentChunkLogDO task,
            String state,
            String reason) {
        Date end = new Date();
        stages.stopAttempt(task, state, reason);
        taskMapper.update(
                Wrappers.lambdaUpdate(KnowledgeDocumentChunkLogDO.class)
                        .eq(KnowledgeDocumentChunkLogDO::getId, task.getId())
                        .set(KnowledgeDocumentChunkLogDO::getStatus, state)
                        .set(
                                KnowledgeDocumentChunkLogDO::getErrorMessage,
                                com.documind.kb.schedule.KnowledgeLogSanitizer.sanitize(reason))
                        .set(KnowledgeDocumentChunkLogDO::getEndTime, end)
                        .set(
                                KnowledgeDocumentChunkLogDO::getTotalDuration,
                                end.getTime() - task.getStartTime().getTime()));
        if (task.getScheduleId() != null && !Boolean.TRUE.equals(task.getSourcePublished()))
            scheduleStates.taskFailed(task, reason);
        if (current(document, task)) {
            documentMapper.update(
                    Wrappers.lambdaUpdate(KnowledgeDocumentDO.class)
                            .eq(KnowledgeDocumentDO::getId, document.getId())
                            .set(KnowledgeDocumentDO::getStatus, state)
                            .set(KnowledgeDocumentDO::getPendingSubtasksCount, 0)
                            .set(KnowledgeDocumentDO::getProcessingStage, state)
                            .set(KnowledgeDocumentDO::getUpdateTime, end));
        }
    }

    private boolean current(KnowledgeDocumentDO document, KnowledgeDocumentChunkLogDO task) {
        return document != null
                && Integer.valueOf(1).equals(document.getEnabled())
                && ("running".equals(document.getStatus())
                        || "finalizing".equals(document.getStatus()))
                && Objects.equals(document.getId(), task.getDocId())
                && Objects.equals(document.getChunkTaskId(), task.getId())
                && Objects.equals(document.getChunkVersion(), task.getTaskVersion());
    }

    private boolean active(KnowledgeDocumentChunkLogDO task) {
        return "pending".equals(task.getStatus()) || "running".equals(task.getStatus());
    }

    private KnowledgeDocumentDO lockDocument(String docId) {
        return documentMapper.selectOne(
                Wrappers.lambdaQuery(KnowledgeDocumentDO.class)
                        .eq(KnowledgeDocumentDO::getId, docId)
                        .last("FOR UPDATE"));
    }

    private void requireSchedule(String id, String token) {
        var schedule =
                scheduleMapper.selectOne(
                        Wrappers.lambdaQuery(KnowledgeDocumentScheduleDO.class)
                                .eq(KnowledgeDocumentScheduleDO::getId, id)
                                .last("FOR UPDATE"));
        if (schedule == null
                || !Integer.valueOf(1).equals(schedule.getEnabled())
                || !Objects.equals(schedule.getLockOwner(), token)
                || schedule.getLockUntil() == null
                || !schedule.getLockUntil().after(new Date())) throw new ClientException("调度租约已失效");
    }

    public record Claim(KnowledgeDocumentDO document, KnowledgeDocumentChunkLogDO task) {}
}
