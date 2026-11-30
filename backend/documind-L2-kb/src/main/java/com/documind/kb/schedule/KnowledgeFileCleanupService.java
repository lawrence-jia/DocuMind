package com.documind.kb.schedule;

import cn.hutool.core.util.IdUtil;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.config.KnowledgeScheduleProperties;
import com.documind.kb.dao.mapper.KnowledgeFileCleanupMapper;
import com.documind.kb.dao.mapper.KnowledgeFileCleanupMapper.Claim;
import com.documind.repository.storage.FileStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
    private final KnowledgeFileCleanupMapper cleanupMapper;
    private final FileStorageService files;
    private final PlatformTransactionManager transactions;
    private final KnowledgeScheduleProperties properties;

    @Transactional
    public String stage(String docId, String execId, String namespace) {
        String key = namespace + "/refresh-" + execId;
        cleanupMapper.insertStaged(IdUtil.getSnowflakeNextIdStr(), docId, key, execId, null);
        return key;
    }

    /** 首次上传同样先记账；截止时间内不回收在途上传。 */
    @Transactional
    public String stageUpload(String docId, String namespace) {
        String key = namespace + "/upload-" + docId;
        Date deadline = new Date(System.currentTimeMillis() + properties.getRunningTimeoutMinutes() * 60_000L);
        cleanupMapper.insertStaged(IdUtil.getSnowflakeNextIdStr(), docId, key, docId, deadline);
        return key;
    }

    /** 与文档删除同事务登记；实际存储删除只会在提交后发生。 */
    @Transactional
    public void retire(String docId, String fileUrl) {
        cleanupMapper.upsertPending(IdUtil.getSnowflakeNextIdStr(), docId, fileUrl, false);
    }

    /** 与文档/索引发布同事务，不能在提交前删除旧文件。 */
    @Transactional
    public void published(String docId, String execId, String candidate, String oldFile) {
        String state = cleanupMapper.lockCandidate(docId, execId, candidate);
        if (!"staged".equals(state)) throw new ClientException("候选文件已失效或正在回收");
        cleanupMapper.deleteCandidate(candidate);
        if (oldFile != null && !Objects.equals(candidate, oldFile)) {
            cleanupMapper.upsertPending(IdUtil.getSnowflakeNextIdStr(), docId, oldFile, true);
        }
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int cleanDue() { return clean(null); }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int cleanDocument(String docId) { return clean(docId); }

    private int clean(String docId) {
        List<String> ids = cleanupMapper.selectDue(docId, properties.getCleanupBatchSize());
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
        Claim claim = cleanupMapper.selectClaim(id);
        if (claim == null) return null;
        if (cleanupMapper.isReferenced(claim.url())) {
            cleanupMapper.deferReferenced(id, later(properties.getCleanupRescanSeconds()));
            return null;
        }
        cleanupMapper.markDeleting(id, claim.attempt(), later(properties.getCleanupClaimSeconds()));
        return claim;
    }

    private void finish(Claim claim, String state, Date next, String error) {
        cleanupMapper.finish(claim.id(), claim.attempt(), state, next, error);
    }

    private Date later(int seconds) { return new Date(System.currentTimeMillis() + seconds * 1000L); }
}
