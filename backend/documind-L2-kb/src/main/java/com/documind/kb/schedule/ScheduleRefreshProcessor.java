package com.documind.kb.schedule;

import com.documind.foundation.context.LoginUser;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.entity.KnowledgeDocumentScheduleDO;
import com.documind.kb.dao.entity.KnowledgeDocumentScheduleExecDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentScheduleExecMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentScheduleMapper;
import com.documind.kb.enums.DocumentStatus;
import com.documind.kb.enums.ScheduleRunStatus;
import com.documind.kb.enums.SourceType;
import com.documind.kb.service.impl.KnowledgeDocumentServiceImpl;
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.storage.dto.StoredFileDTO;
import com.documind.repository.storage.fetcher.RemoteFileFetcher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.InputStream;
import java.nio.file.Files;
import java.util.Date;

/**
 * 远程文档定时刷新执行器（严格对齐 Ragent ScheduleRefreshProcessor）
 * 包含三级渐进式比对（ETag -> SHA-256）与无感知重分块落库
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ScheduleRefreshProcessor {

    private static final String SYSTEM_USER = "system";

    private final KnowledgeDocumentScheduleMapper scheduleMapper;
    private final KnowledgeDocumentScheduleExecMapper execMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeBaseMapper kbMapper;
    private final KnowledgeDocumentServiceImpl documentService;
    private final FileStorageService fileStorageService;
    private final RemoteFileFetcher remoteFileFetcher;
    private final ScheduleLockManager lockManager;
    private final ScheduleStateManager stateManager;
    private final DocumentStatusHelper documentStatusHelper;

    public void process(ScheduleLockLease lease) {
        if (lease == null) {
            return;
        }
        String scheduleId = lease.scheduleId();
        Date startTime = new Date();

        ScheduleLockManager.ScheduleLockHeartbeat heartbeat;
        try {
            heartbeat = lockManager.startHeartbeat(lease);
        } catch (Exception e) {
            log.error("定时刷新启动锁心跳失败: scheduleId={}", lease.scheduleId(), e);
            lockManager.release(lease);
            return;
        }

        KnowledgeDocumentDO document = null;
        StoredFileDTO newStored = null;
        String oldFileUrl = null;

        try {
            KnowledgeDocumentScheduleDO schedule = scheduleMapper.selectById(scheduleId);
            if (schedule == null) {
                return;
            }

            document = documentMapper.selectById(schedule.getDocId());
            if (document == null || (document.getDeleted() != null && document.getDeleted() == 1)) {
                log.info("文档不存在或已删除，停止本次调度: docId={}", schedule.getDocId());
                return;
            }
            if (document.getEnabled() != null && document.getEnabled() == 0) {
                log.info("文档已禁用，跳过本次调度: docId={}", schedule.getDocId());
                return;
            }

            String cron = document.getScheduleCron();
            boolean enabled = document.getScheduleEnabled() != null && document.getScheduleEnabled() == 1;
            if (!StringUtils.hasText(cron) || !SourceType.URL.getValue().equalsIgnoreCase(document.getSourceType())) {
                enabled = false;
            }

            Date nextRunTime;
            if (enabled) {
                nextRunTime = CronScheduleHelper.nextRunTime(cron, startTime);
                if (nextRunTime == null) {
                    log.warn("无法计算下次执行时间: cron={}", cron);
                    return;
                }
            } else {
                return;
            }

            KnowledgeDocumentScheduleExecDO exec = KnowledgeDocumentScheduleExecDO.builder()
                    .scheduleId(scheduleId)
                    .docId(document.getId())
                    .kbId(document.getKbId())
                    .status(ScheduleRunStatus.RUNNING.getCode())
                    .startTime(startTime)
                    .build();
            execMapper.insert(exec);

            ScheduleStateContext ctx = ScheduleStateContext.builder()
                    .execId(exec.getId())
                    .docId(document.getId())
                    .kbId(document.getKbId())
                    .cronExpr(cron)
                    .startTime(startTime)
                    .nextRunTime(nextRunTime)
                    .build();

            // 1. 三级增量检测：比对 ETag、Last-Modified 与内容 SHA-256
            try (RemoteFileFetcher.RemoteFetchResult fetchResult = remoteFileFetcher.fetchIfChanged(
                    document.getSourceLocation(),
                    schedule.getLastEtag(),
                    schedule.getLastModified(),
                    schedule.getLastContentHash(),
                    document.getDocName()
            )) {
                if (!fetchResult.changed()) {
                    log.info("远程文档未发生变更，跳过更新: docId={}", document.getId());
                    stateManager.markSkippedIfOwned(lease, ctx, fetchResult);
                    return;
                }

                if (DocumentStatus.RUNNING.getCode().equals(document.getStatus())) {
                    log.info("文档正在分块处理中，跳过本次调度: docId={}", document.getId());
                    stateManager.markSkippedIfOwned(lease, ctx, "文档正在分块中，跳过本次调度");
                    return;
                }

                if (!documentStatusHelper.tryMarkRunning(document.getId())) {
                    stateManager.markSkippedIfOwned(lease, ctx, "抢占文档运行权失败");
                    return;
                }

                KnowledgeBaseDO kbDO = kbMapper.selectById(document.getKbId());
                if (kbDO == null) {
                    throw new ClientException("知识库不存在");
                }

                oldFileUrl = document.getFileUrl();
                // 2. 将新的远程临时文件上传到 RustFS
                try (InputStream tempIn = Files.newInputStream(fetchResult.tempFile())) {
                    newStored = fileStorageService.upload(
                            kbDO.getCollectionName(),
                            tempIn,
                            fetchResult.size(),
                            fetchResult.fileName(),
                            fetchResult.contentType()
                    );
                }

                // 3. 切换文档元数据并执行重新分块与向量化
                documentStatusHelper.applyRefreshedFileMetadata(document.getId(), newStored);

                UserContext.set(LoginUser.builder().username(SYSTEM_USER).build());
                try {
                    documentService.executeChunk(document.getId());
                } finally {
                    UserContext.clear();
                }

                // 4. 写回调度成功状态
                stateManager.markSuccessIfOwned(lease, ctx, fetchResult, newStored);
                log.info("定时增量刷新文档成功完成: docId={}", document.getId());
            }
        } catch (Exception e) {
            log.error("定时刷新执行异常: scheduleId={}", scheduleId, e);
            if (document != null) {
                documentStatusHelper.markFailedIfRunning(document.getId());
            }
        } finally {
            heartbeat.close();
            lockManager.release(lease);
        }
    }
}
