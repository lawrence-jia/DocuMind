package com.documind.kb.schedule;

import cn.hutool.core.util.IdUtil;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.config.KnowledgeScheduleProperties;
import com.documind.repository.storage.FileStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Date;
import java.util.List;
import java.util.Objects;

/** 文件删除的数据库 outbox；网络删除在事务外执行，失败只重试删除。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeFileCleanupService {
    private final JdbcTemplate jdbc;
    private final FileStorageService files;
    private final PlatformTransactionManager transactions;
    private final KnowledgeScheduleProperties properties;

    @Transactional
    public String stage(String docId, String execId, String namespace) {
        String key = namespace + "/refresh-" + execId;
        jdbc.update("INSERT INTO t_knowledge_file_cleanup(id,doc_id,file_url,exec_id,state,next_attempt_time) VALUES (?,?,?,?, 'staged',CURRENT_TIMESTAMP)",
                IdUtil.getSnowflakeNextIdStr(), docId, key, execId);
        return key;
    }

    /** 首次上传同样先记账；截止时间内不回收在途上传。 */
    @Transactional
    public String stageUpload(String docId, String namespace) {
        String key = namespace + "/upload-" + docId;
        jdbc.update("INSERT INTO t_knowledge_file_cleanup(id,doc_id,file_url,exec_id,state,deadline,next_attempt_time) VALUES (?,?,?,?,'staged',?,CURRENT_TIMESTAMP)",
                IdUtil.getSnowflakeNextIdStr(), docId, key, docId,
                new Date(System.currentTimeMillis() + properties.getRunningTimeoutMinutes() * 60_000L));
        return key;
    }

    /** 与文档删除同事务登记；实际存储删除只会在提交后发生。 */
    @Transactional
    public void retire(String docId, String fileUrl) {
        jdbc.update("""
                INSERT INTO t_knowledge_file_cleanup(id,doc_id,file_url,state,next_attempt_time)
                VALUES (?,?,?,'pending',CURRENT_TIMESTAMP)
                ON CONFLICT (file_url) DO UPDATE SET state='pending',next_attempt_time=CURRENT_TIMESTAMP,update_time=CURRENT_TIMESTAMP
                """, IdUtil.getSnowflakeNextIdStr(), docId, fileUrl);
    }

    /** 与文档/索引发布同事务，不能在提交前删除旧文件。 */
    @Transactional
    public void published(String docId, String execId, String candidate, String oldFile) {
        List<String> states = jdbc.queryForList("SELECT state FROM t_knowledge_file_cleanup WHERE file_url=? AND exec_id=? AND doc_id=? AND (deadline IS NULL OR deadline>CURRENT_TIMESTAMP) FOR UPDATE", String.class,
                candidate, execId, docId);
        if (states.isEmpty() || !"staged".equals(states.get(0))) throw new ClientException("候选文件已失效或正在回收");
        jdbc.update("DELETE FROM t_knowledge_file_cleanup WHERE file_url=?", candidate);
        if (oldFile != null && !Objects.equals(candidate, oldFile)) {
            jdbc.update("""
                    INSERT INTO t_knowledge_file_cleanup(id,doc_id,file_url,state,next_attempt_time)
                    VALUES (?,?,?,'pending',CURRENT_TIMESTAMP)
                    ON CONFLICT (file_url) DO UPDATE SET state='pending',exec_id=NULL,
                    next_attempt_time=CURRENT_TIMESTAMP,update_time=CURRENT_TIMESTAMP
                    """, IdUtil.getSnowflakeNextIdStr(), docId, oldFile);
        }
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int cleanDue() { return clean(null); }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int cleanDocument(String docId) { return clean(docId); }

    private static final String ELIGIBLE = """
            q.next_attempt_time <= CURRENT_TIMESTAMP AND
            (q.state IN ('pending','deleting','deleted') OR
             (q.state='staged' AND ((e.id IS NULL AND (q.deadline IS NULL OR q.deadline <= CURRENT_TIMESTAMP)) OR e.status <> 'running' OR e.deadline <= CURRENT_TIMESTAMP)))
            """;

    private int clean(String docId) {
        String filter = docId == null ? "" : " AND q.doc_id=?";
        Object[] args = docId == null ? new Object[]{properties.getCleanupBatchSize()} : new Object[]{docId, properties.getCleanupBatchSize()};
        List<String> ids = jdbc.queryForList("SELECT q.id FROM t_knowledge_file_cleanup q LEFT JOIN t_knowledge_document_schedule_exec e ON e.id=q.exec_id WHERE "
                + ELIGIBLE + filter + " ORDER BY q.next_attempt_time,q.id LIMIT ?", String.class, args);
        int deleted = 0;
        for (String id : ids) {
            Claim claim = new TransactionTemplate(transactions).execute(status -> claim(id));
            if (claim == null) continue;
            try {
                files.deleteByUrl(claim.url());
                // 候选上传可能在进程失联后才到达存储端，保留墓碑定期再删；旧文件不会再次上传。
                Date next = claim.execId() == null ? null : later(properties.getCleanupRescanSeconds());
                finish(claim, "deleted", next, null);
                deleted++;
            } catch (Exception e) {
                finish(claim, "pending", later(properties.getCleanupRetrySeconds()), e.toString());
                log.warn("文件回收失败，已保留待清理记录: key={}", claim.url(), e);
            }
        }
        return deleted;
    }

    private Claim claim(String id) {
        var rows = jdbc.query("SELECT q.id,q.file_url,q.exec_id,q.attempts FROM t_knowledge_file_cleanup q LEFT JOIN t_knowledge_document_schedule_exec e ON e.id=q.exec_id WHERE q.id=? AND "
                        + ELIGIBLE + " FOR UPDATE OF q SKIP LOCKED",
                (rs,n) -> new Claim(rs.getString(1),rs.getString(2),rs.getString(3),rs.getInt(4)+1), id);
        if (rows.isEmpty()) return null;
        Claim claim = rows.get(0);
        boolean referenced = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM t_knowledge_document WHERE file_url=? AND deleted=0)", Boolean.class, claim.url()));
        if (referenced) {
            jdbc.update("UPDATE t_knowledge_file_cleanup SET next_attempt_time=?,last_error='文件仍被文档引用' WHERE id=?",
                    later(properties.getCleanupRescanSeconds()), id);
            return null;
        }
        jdbc.update("UPDATE t_knowledge_file_cleanup SET state='deleting',attempts=?,next_attempt_time=?,update_time=CURRENT_TIMESTAMP WHERE id=?",
                claim.attempt(), later(properties.getCleanupClaimSeconds()), id);
        return claim;
    }

    private void finish(Claim claim, String state, Date next, String error) {
        jdbc.update("UPDATE t_knowledge_file_cleanup SET state=?,next_attempt_time=?,last_error=?,update_time=CURRENT_TIMESTAMP WHERE id=? AND state='deleting' AND attempts=?",
                state, next, error, claim.id(), claim.attempt());
    }
    private Date later(int seconds) { return new Date(System.currentTimeMillis() + seconds * 1000L); }
    private record Claim(String id, String url, String execId, int attempt) { }
}
