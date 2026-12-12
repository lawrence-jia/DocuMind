package com.documind.kb.dao.mapper;

import com.documind.foundation.database.IdGenerator;
import com.documind.foundation.database.JooqPgSupport;
import com.documind.jooq.tables.records.TKnowledgeDocumentScheduleRecord;
import com.documind.kb.dao.entity.KnowledgeDocumentScheduleDO;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;

import static com.documind.jooq.Tables.T_KNOWLEDGE_DOCUMENT_SCHEDULE;

/**
 * 知识库文档定时刷新任务 Mapper（jOOQ 实现）
 */
@Repository
@RequiredArgsConstructor
public class KnowledgeDocumentScheduleMapper {

    private static final short ENABLED = (short) 1;

    private final DSLContext dsl;

    public KnowledgeDocumentScheduleDO selectById(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ID.eq(id))
                .fetchOne(this::toDO);
    }

    public KnowledgeDocumentScheduleDO selectByIdForUpdate(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ID.eq(id))
                .forUpdate()
                .fetchOne(this::toDO);
    }

    public KnowledgeDocumentScheduleDO findByDocId(String docId) {
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.DOC_ID.eq(docId))
                .fetchOne(this::toDO);
    }

    public KnowledgeDocumentScheduleDO findByDocIdForUpdate(String docId) {
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.DOC_ID.eq(docId))
                .forUpdate()
                .fetchOne(this::toDO);
    }

    public List<KnowledgeDocumentScheduleDO> listDueSchedules(Date now, int limit) {
        LocalDateTime ldt = JooqPgSupport.toLocalDateTime(now);
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ENABLED.eq(ENABLED))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE.CRON_EXPR.isNotNull())
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE.NEXT_RUN_TIME.isNull()
                        .or(T_KNOWLEDGE_DOCUMENT_SCHEDULE.NEXT_RUN_TIME.le(ldt)))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_UNTIL.isNull()
                        .or(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_UNTIL.lt(ldt)))
                .orderBy(T_KNOWLEDGE_DOCUMENT_SCHEDULE.NEXT_RUN_TIME.asc())
                .limit(limit)
                .fetch(this::toDO);
    }

    public int tryAcquireLock(String id, String lockOwner, Date lockUntil, Date now) {
        LocalDateTime nowLdt = JooqPgSupport.toLocalDateTime(now);
        return dsl.update(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_OWNER, lockOwner)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_UNTIL, JooqPgSupport.toLocalDateTime(lockUntil))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.UPDATE_TIME, nowLdt)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ID.eq(id))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ENABLED.eq(ENABLED))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE.NEXT_RUN_TIME.isNull()
                        .or(T_KNOWLEDGE_DOCUMENT_SCHEDULE.NEXT_RUN_TIME.le(nowLdt)))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_UNTIL.isNull()
                        .or(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_UNTIL.lt(nowLdt)))
                .execute();
    }

    public int renewLock(String id, String lockOwner, Date lockUntil) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_UNTIL, JooqPgSupport.toLocalDateTime(lockUntil))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ID.eq(id))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_OWNER.eq(lockOwner))
                .execute();
    }

    public int releaseLock(String id, String lockOwner) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_OWNER, (String) null)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_UNTIL, (LocalDateTime) null)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ID.eq(id))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_OWNER.eq(lockOwner))
                .execute();
    }

    public int publishSuccess(String id, String lockOwner, Date now, Date lastRunTime, Date nextRunTime,
                              String etag, String lastModified, String contentHash) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_STATUS, "success")
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_ERROR, (String) null)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_RUN_TIME, JooqPgSupport.toLocalDateTime(lastRunTime))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_SUCCESS_TIME, JooqPgSupport.toLocalDateTime(now))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.NEXT_RUN_TIME, JooqPgSupport.toLocalDateTime(nextRunTime))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_ETAG, etag)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_MODIFIED, lastModified)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_CONTENT_HASH, contentHash)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_OWNER, (String) null)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_UNTIL, (LocalDateTime) null)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ID.eq(id))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_OWNER.eq(lockOwner))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_UNTIL.gt(JooqPgSupport.toLocalDateTime(now)))
                .execute();
    }

    public int finishRun(String id, String lockOwner, Date lastRunTime, Date nextRunTime,
                         String status, String error, boolean hasFetched,
                         String etag, String lastModified, String contentHash) {
        var step = dsl.update(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_RUN_TIME, JooqPgSupport.toLocalDateTime(lastRunTime))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.NEXT_RUN_TIME, JooqPgSupport.toLocalDateTime(nextRunTime))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_STATUS, status)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_ERROR, error)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_OWNER, (String) null)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_UNTIL, (LocalDateTime) null)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.UPDATE_TIME, LocalDateTime.now());
        if (hasFetched) {
            step = step.set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_ETAG, etag)
                    .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_MODIFIED, lastModified)
                    .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_CONTENT_HASH, contentHash);
        }
        return step.where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ID.eq(id))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_OWNER.eq(lockOwner))
                .execute();
    }

    public int disableSchedule(String id, String status, String error, Date lastRunTime) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ENABLED, (short) 0)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.NEXT_RUN_TIME, (LocalDateTime) null)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_OWNER, (String) null)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_UNTIL, (LocalDateTime) null)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_STATUS, status)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_ERROR, error)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_RUN_TIME, JooqPgSupport.toLocalDateTime(lastRunTime))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ID.eq(id))
                .execute();
    }

    public long countOwnedLock(String id, String lockOwner, Date now) {
        Long count = dsl.selectCount()
                .from(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ID.eq(id))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_OWNER.eq(lockOwner))
                .and(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_UNTIL.ge(JooqPgSupport.toLocalDateTime(now)))
                .fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    public int insert(KnowledgeDocumentScheduleDO s) {
        if (s.getId() == null) {
            s.setId(IdGenerator.nextIdStr());
        }
        LocalDateTime now = LocalDateTime.now();
        if (s.getCreateTime() == null) {
            s.setCreateTime(JooqPgSupport.toDate(now));
        }
        if (s.getUpdateTime() == null) {
            s.setUpdateTime(JooqPgSupport.toDate(now));
        }
        return dsl.insertInto(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ID, s.getId())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.DOC_ID, s.getDocId())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.KB_ID, s.getKbId())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.CRON_EXPR, s.getCronExpr())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ENABLED, s.getEnabled() == null ? null : s.getEnabled().shortValue())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.NEXT_RUN_TIME, JooqPgSupport.toLocalDateTime(s.getNextRunTime()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_RUN_TIME, JooqPgSupport.toLocalDateTime(s.getLastRunTime()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_SUCCESS_TIME, JooqPgSupport.toLocalDateTime(s.getLastSuccessTime()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_STATUS, s.getLastStatus())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_ERROR, s.getLastError())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_ETAG, s.getLastEtag())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_MODIFIED, s.getLastModified())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_CONTENT_HASH, s.getLastContentHash())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_OWNER, s.getLockOwner())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_UNTIL, JooqPgSupport.toLocalDateTime(s.getLockUntil()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.CREATE_TIME, JooqPgSupport.toLocalDateTime(s.getCreateTime()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.UPDATE_TIME, JooqPgSupport.toLocalDateTime(s.getUpdateTime()))
                .execute();
    }

    public int updateById(KnowledgeDocumentScheduleDO s) {
        LocalDateTime updateTime = s.getUpdateTime() != null
                ? JooqPgSupport.toLocalDateTime(s.getUpdateTime())
                : LocalDateTime.now();
        return dsl.update(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.CRON_EXPR, s.getCronExpr())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ENABLED, s.getEnabled() == null ? null : s.getEnabled().shortValue())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.NEXT_RUN_TIME, JooqPgSupport.toLocalDateTime(s.getNextRunTime()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_RUN_TIME, JooqPgSupport.toLocalDateTime(s.getLastRunTime()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_SUCCESS_TIME, JooqPgSupport.toLocalDateTime(s.getLastSuccessTime()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_STATUS, s.getLastStatus())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_ERROR, s.getLastError())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_ETAG, s.getLastEtag())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_MODIFIED, s.getLastModified())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LAST_CONTENT_HASH, s.getLastContentHash())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_OWNER, s.getLockOwner())
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.LOCK_UNTIL, JooqPgSupport.toLocalDateTime(s.getLockUntil()))
                .set(T_KNOWLEDGE_DOCUMENT_SCHEDULE.UPDATE_TIME, updateTime)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.ID.eq(s.getId()))
                .execute();
    }

    public int deleteByDocId(String docId) {
        return dsl.deleteFrom(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.DOC_ID.eq(docId))
                .execute();
    }

    public int deleteByKbId(String kbId) {
        return dsl.deleteFrom(T_KNOWLEDGE_DOCUMENT_SCHEDULE)
                .where(T_KNOWLEDGE_DOCUMENT_SCHEDULE.KB_ID.eq(kbId))
                .execute();
    }

    private KnowledgeDocumentScheduleDO toDO(TKnowledgeDocumentScheduleRecord r) {
        return KnowledgeDocumentScheduleDO.builder()
                .id(r.getId())
                .docId(r.getDocId())
                .kbId(r.getKbId())
                .cronExpr(r.getCronExpr())
                .enabled(r.getEnabled() == null ? null : r.getEnabled().intValue())
                .nextRunTime(JooqPgSupport.toDate(r.getNextRunTime()))
                .lastRunTime(JooqPgSupport.toDate(r.getLastRunTime()))
                .lastSuccessTime(JooqPgSupport.toDate(r.getLastSuccessTime()))
                .lastStatus(r.getLastStatus())
                .lastError(r.getLastError())
                .lastEtag(r.getLastEtag())
                .lastModified(r.getLastModified())
                .lastContentHash(r.getLastContentHash())
                .lockOwner(r.getLockOwner())
                .lockUntil(JooqPgSupport.toDate(r.getLockUntil()))
                .createTime(JooqPgSupport.toDate(r.getCreateTime()))
                .updateTime(JooqPgSupport.toDate(r.getUpdateTime()))
                .build();
    }
}
