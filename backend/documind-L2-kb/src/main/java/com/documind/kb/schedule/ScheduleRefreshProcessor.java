package com.documind.kb.schedule;

import com.documind.foundation.context.LoginUser;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.mq.event.KnowledgeDocumentChunkEvent;
import com.documind.kb.service.KnowledgeDocumentService;
import com.documind.kb.service.impl.KnowledgeDocumentTaskService;
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.storage.fetcher.RemoteFileFetcher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import java.nio.file.Files;
import java.util.Date;
import java.util.concurrent.ConcurrentHashMap;

/** 刷新只编排 I/O；状态、发布和回收分别由持久服务负责。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ScheduleRefreshProcessor {
    private final KnowledgeBaseMapper kbMapper;
    private final KnowledgeDocumentService documentService;
    private final FileStorageService fileStorageService;
    private final RemoteFileFetcher remoteFileFetcher;
    private final ScheduleLockManager lockManager;
    private final ScheduleStateManager stateManager;
    private final KnowledgeDocumentTaskService taskService;
    private final KnowledgeFileCleanupJob cleanup;
    private final com.documind.doc.parser.DocumentExtractor documentParser;
    private final ConcurrentHashMap<String, Running> running = new ConcurrentHashMap<>();

    public Result process(ScheduleLockLease lease) {
        ScheduleStateManager.Started started = null;
        ScheduleLockManager.ScheduleLockHeartbeat heartbeat = null;
        KnowledgeDocumentChunkEvent task = null;
        Running execution = null;
        try {
            started = stateManager.begin(lease);
            if (started == null) return new Result(false, null);
            var document = started.document();
            execution = new Running(Thread.currentThread(), started.execution().getDeadline());
            running.put(started.execution().getId(), execution);
            heartbeat = lockManager.startHeartbeat(lease, started.execution().getDeadline());
            String baselineHash = started.schedule().getLastContentHash();
            if (baselineHash == null && document.getDataSourceId() != null
                    && ("completed".equals(document.getStatus()) || "success".equals(document.getStatus()))) {
                baselineHash = document.getFileHash();
            }
            try (var fetched = remoteFileFetcher.fetchIfChanged(document.getSourceLocation(), started.schedule().getLastEtag(),
                    started.schedule().getLastModified(), baselineHash, document.getDocName())) {
                if (!fetched.changed()) {
                    boolean saved = stateManager.markSkippedIfOwned(lease, started.context(), fetched);
                    log.info("刷新未变更, docId={}, 状态已确认={}", document.getId(), saved);
                    return new Result(false, saved ? null : "文档刷新已失效");
                }
                var kb = kbMapper.selectById(document.getKbId());
                if (kb == null) throw new ClientException("知识库不存在");
                String key = stateManager.stage(lease, started.execution().getId(), kb.getCollectionName(), fetched);
                com.documind.repository.storage.dto.StoredFileDTO stored;
                try (var stream = new java.io.BufferedInputStream(java.nio.file.Files.newInputStream(fetched.tempFile()))) {
                    String mime = documentParser.detectSupportedType(stream, fetched.fileName(), document.getParserEngine());
                    stored = fileStorageService.uploadAtKey(key, stream, fetched.size(), fetched.fileName(), mime);
                    stored.setContentHash(fetched.contentHash());
                }
                task = taskService.prepare(document, "system");
                task.setTaskId(started.execution().getId());
                taskService.accept(task, lease);
                UserContext.set(LoginUser.builder().username("system").build());
                boolean published;
                try { published = documentService.executeRefresh(task, stored); }
                finally { UserContext.clear(); }
                String error = published ? null : "分块失败或任务已失效，未重新执行";
                if (error != null) stateManager.markFailedIfOwned(lease, started.context(), error);
                // 成功摘要已在发布事务内提交，这里不再另写一次“成功”。
                log.info("刷新结束, docId={}, execId={}, 已发布={}", document.getId(), started.execution().getId(), published);
                return new Result(published, error);
            }
        } catch (Exception e) {
            log.error("刷新失败，不重新执行: scheduleId={}, reason={}", lease.scheduleId(), KnowledgeLogSanitizer.sanitize(e.getMessage()));
            boolean committed = task != null && taskService.fail(task, e.getMessage());
            if (!committed && started != null) stateManager.markFailedIfOwned(lease, started.context(), e.getMessage());
            return new Result(false, e.getMessage() == null ? "文档刷新失败" : e.getMessage());
        } finally {
            if (execution != null) execution.close();
            if (started != null) running.remove(started.execution().getId());
            if (heartbeat != null) heartbeat.close();
            try { lockManager.release(lease); }
            finally {
                if (started != null) {
                    try { cleanup.request(started.document().getId()); }
                    catch (Exception e) { log.warn("文件回收未完成，持久记录保留给清理任务", e); }
                }
            }
        }
    }

    public record Result(boolean updated, String error) { }

    /** 超时恢复同时打断本进程中的下载/模型 I/O；未响应中断的线程仍被发布版本与截止时间拦截。 */
    public void interruptExpired() { running.values().forEach(Running::interruptIfExpired); }
    private static final class Running {
        private final Thread thread;
        private final Date deadline;
        private boolean closed;
        private boolean interrupted;
        private Running(Thread thread, Date deadline) { this.thread=thread; this.deadline=deadline; }
        private synchronized void interruptIfExpired() {
            if (!closed && !interrupted && !deadline.after(new Date())) { interrupted=true; thread.interrupt(); }
        }
        private synchronized void close() { closed=true; }
    }
}
