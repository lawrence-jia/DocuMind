package com.documind.kb.dao.mapper;

import com.documind.foundation.database.IdGenerator;
import com.documind.foundation.database.JooqPgSupport;
import com.documind.foundation.database.PageResult;
import com.documind.jooq.tables.records.TKnowledgeDocumentScheduleExecRecord;
import com.documind.kb.dao.entity.KnowledgeDocumentScheduleExecDO;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;

import static com.documind.jooq.Tables.T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC;

/**
 * 知识库文档定时刷新执行记录 Mapper（jOOQ 实现）
 */
@Repository
@RequiredArgsConstructor
public class KnowledgeDocumentScheduleExecMapper {

    private final DSLContext dsl;

    public KnowledgeDocumentScheduleExecDO selectById(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.ID.eq(id))
                .fetchOne(this::toDO);
    }

    public KnowledgeDocumentScheduleExecDO selectByIdForUpdate(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.ID.eq(id))
                .forUpdate()
                .fetchOne(this::toDO);
    }

    public List<KnowledgeDocumentScheduleExecDO> listRunningByDocId(String docId) {
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.DOC_ID.eq(docId))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.STATUS.eq("running"))
                .fetch(this::toDO);
    }

    public PageResult<KnowledgeDocumentScheduleExecDO> findPageByDocId(String docId, long current, long size) {
        var cond = T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.DOC_ID.eq(docId);
        Long total = dsl.selectCount().from(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC).where(cond).fetchOne(0, Long.class);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return PageResult.empty(current, size);
        }
        long offset = (current - 1L) * size;
        List<KnowledgeDocumentScheduleExecDO> records = dsl.selectFrom(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC)
                .where(cond)
                .orderBy(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.CREATE_TIME.desc(), T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.ID.desc())
                .limit(size)
                .offset(offset)
                .fetch(this::toDO);
        return PageResult.of(records, totalCount, current, size);
    }

    public List<KnowledgeDocumentScheduleExecDO> listExpiredRunning(Date now, int limit) {
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.STATUS.eq("running"))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.DEADLINE.isNotNull())
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.DEADLINE.lt(JooqPgSupport.toLocalDateTime(now)))
                .orderBy(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.DEADLINE.asc())
                .limit(limit)
                .fetch(this::toDO);
    }

    public int insert(KnowledgeDocumentScheduleExecDO e) {
        if (e.getId() == null) {
            e.setId(IdGenerator.nextIdStr());
        }
        LocalDateTime now = LocalDateTime.now();
        if (e.getCreateTime() == null) {
            e.setCreateTime(JooqPgSupport.toDate(now));
        }
        if (e.getUpdateTime() == null) {
            e.setUpdateTime(JooqPgSupport.toDate(now));
        }
        return dsl.insertInto(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.ID, e.getId())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.SCHEDULE_ID, e.getScheduleId())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.DOC_ID, e.getDocId())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.KB_ID, e.getKbId())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.STATUS, e.getStatus())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.MESSAGE, e.getMessage())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.LOCK_TOKEN, e.getLockToken())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.DEADLINE, JooqPgSupport.toLocalDateTime(e.getDeadline()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.NEXT_RUN_TIME, JooqPgSupport.toLocalDateTime(e.getNextRunTime()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.OLD_FILE_URL, e.getOldFileUrl())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.CANDIDATE_URL, e.getCandidateUrl())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.START_TIME, JooqPgSupport.toLocalDateTime(e.getStartTime()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.END_TIME, JooqPgSupport.toLocalDateTime(e.getEndTime()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.FILE_NAME, e.getFileName())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.FILE_SIZE, e.getFileSize())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.CONTENT_HASH, e.getContentHash())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.ETAG, e.getEtag())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.LAST_MODIFIED, e.getLastModified())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.CREATE_TIME, JooqPgSupport.toLocalDateTime(e.getCreateTime()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.UPDATE_TIME, JooqPgSupport.toLocalDateTime(e.getUpdateTime()))
                .execute();
    }

    public int updateById(KnowledgeDocumentScheduleExecDO e) {
        LocalDateTime updateTime = e.getUpdateTime() != null
                ? JooqPgSupport.toLocalDateTime(e.getUpdateTime())
                : LocalDateTime.now();
        return dsl.update(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.STATUS, e.getStatus())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.MESSAGE, e.getMessage())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.DEADLINE, JooqPgSupport.toLocalDateTime(e.getDeadline()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.NEXT_RUN_TIME, JooqPgSupport.toLocalDateTime(e.getNextRunTime()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.OLD_FILE_URL, e.getOldFileUrl())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.CANDIDATE_URL, e.getCandidateUrl())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.END_TIME, JooqPgSupport.toLocalDateTime(e.getEndTime()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.FILE_NAME, e.getFileName())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.FILE_SIZE, e.getFileSize())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.CONTENT_HASH, e.getContentHash())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.ETAG, e.getEtag())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.LAST_MODIFIED, e.getLastModified())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.UPDATE_TIME, updateTime)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.ID.eq(e.getId()))
                .execute();
    }

    public int deleteExpired(Date cutoff) {
        return dsl.deleteFrom(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.STATUS.in("success", "failed", "skipped"))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.END_TIME.lt(JooqPgSupport.toLocalDateTime(cutoff)))
                .execute();
    }

    private KnowledgeDocumentScheduleExecDO toDO(TKnowledgeDocumentScheduleExecRecord r) {
        return KnowledgeDocumentScheduleExecDO.builder()
                .id(r.getId())
                .scheduleId(r.getScheduleId())
                .docId(r.getDocId())
                .kbId(r.getKbId())
                .status(r.getStatus())
                .message(r.getMessage())
                .lockToken(r.getLockToken())
                .deadline(JooqPgSupport.toDate(r.getDeadline()))
                .nextRunTime(JooqPgSupport.toDate(r.getNextRunTime()))
                .oldFileUrl(r.getOldFileUrl())
                .candidateUrl(r.getCandidateUrl())
                .startTime(JooqPgSupport.toDate(r.getStartTime()))
                .endTime(JooqPgSupport.toDate(r.getEndTime()))
                .fileName(r.getFileName())
                .fileSize(r.getFileSize())
                .contentHash(r.getContentHash())
                .etag(r.getEtag())
                .lastModified(r.getLastModified())
                .createTime(JooqPgSupport.toDate(r.getCreateTime()))
                .updateTime(JooqPgSupport.toDate(r.getUpdateTime()))
                .build();
    }
}
