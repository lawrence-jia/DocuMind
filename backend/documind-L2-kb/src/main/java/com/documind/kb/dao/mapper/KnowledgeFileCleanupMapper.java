package com.documind.kb.dao.mapper;

import com.documind.foundation.database.JooqPgSupport;
import lombok.RequiredArgsConstructor;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;

import static com.documind.jooq.Tables.T_KNOWLEDGE_DOCUMENT;
import static com.documind.jooq.Tables.T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC;
import static com.documind.jooq.Tables.T_KNOWLEDGE_FILE_CLEANUP;

@Repository
@RequiredArgsConstructor
public class KnowledgeFileCleanupMapper {

    private static final short NOT_DELETED = (short) 0;

    private final DSLContext dsl;

    public void insertStaged(String id, String docId, String url, String execId, Date deadline) {
        dsl.insertInto(T_KNOWLEDGE_FILE_CLEANUP)
                .set(T_KNOWLEDGE_FILE_CLEANUP.ID, id)
                .set(T_KNOWLEDGE_FILE_CLEANUP.DOC_ID, docId)
                .set(T_KNOWLEDGE_FILE_CLEANUP.FILE_URL, url)
                .set(T_KNOWLEDGE_FILE_CLEANUP.EXEC_ID, execId)
                .set(T_KNOWLEDGE_FILE_CLEANUP.STATE, "staged")
                .set(T_KNOWLEDGE_FILE_CLEANUP.DEADLINE, JooqPgSupport.toLocalDateTime(deadline))
                .set(T_KNOWLEDGE_FILE_CLEANUP.NEXT_ATTEMPT_TIME, LocalDateTime.now())
                .execute();
    }

    public void upsertPending(String id, String docId, String url, boolean clearExecution) {
        LocalDateTime now = LocalDateTime.now();
        var step = dsl.insertInto(T_KNOWLEDGE_FILE_CLEANUP)
                .set(T_KNOWLEDGE_FILE_CLEANUP.ID, id)
                .set(T_KNOWLEDGE_FILE_CLEANUP.DOC_ID, docId)
                .set(T_KNOWLEDGE_FILE_CLEANUP.FILE_URL, url)
                .set(T_KNOWLEDGE_FILE_CLEANUP.STATE, "pending")
                .set(T_KNOWLEDGE_FILE_CLEANUP.NEXT_ATTEMPT_TIME, now)
                .onConflict(T_KNOWLEDGE_FILE_CLEANUP.FILE_URL)
                .doUpdate()
                .set(T_KNOWLEDGE_FILE_CLEANUP.STATE, "pending");
        if (clearExecution) {
            step = step.set(T_KNOWLEDGE_FILE_CLEANUP.EXEC_ID, (String) null);
        }
        step.set(T_KNOWLEDGE_FILE_CLEANUP.NEXT_ATTEMPT_TIME, now)
                .set(T_KNOWLEDGE_FILE_CLEANUP.UPDATE_TIME, now)
                .execute();
    }

    public String lockCandidate(String docId, String execId, String url) {
        return dsl.select(T_KNOWLEDGE_FILE_CLEANUP.STATE)
                .from(T_KNOWLEDGE_FILE_CLEANUP)
                .where(T_KNOWLEDGE_FILE_CLEANUP.FILE_URL.eq(url))
                .and(T_KNOWLEDGE_FILE_CLEANUP.EXEC_ID.eq(execId))
                .and(T_KNOWLEDGE_FILE_CLEANUP.DOC_ID.eq(docId))
                .and(T_KNOWLEDGE_FILE_CLEANUP.DEADLINE.isNull()
                        .or(T_KNOWLEDGE_FILE_CLEANUP.DEADLINE.gt(LocalDateTime.now())))
                .forUpdate()
                .fetchOne(T_KNOWLEDGE_FILE_CLEANUP.STATE);
    }

    public void deleteCandidate(String url) {
        dsl.deleteFrom(T_KNOWLEDGE_FILE_CLEANUP)
                .where(T_KNOWLEDGE_FILE_CLEANUP.FILE_URL.eq(url))
                .execute();
    }

    public List<String> selectDue(String docId, int limit) {
        var q = T_KNOWLEDGE_FILE_CLEANUP.as("q");
        var e = T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.as("e");
        Condition cond = cleanupQueueCondition(q, e);
        if (docId != null) {
            cond = cond.and(q.DOC_ID.eq(docId));
        }
        return dsl.select(q.ID)
                .from(q)
                .leftJoin(e).on(e.ID.eq(q.EXEC_ID))
                .where(cond)
                .orderBy(q.NEXT_ATTEMPT_TIME, q.ID)
                .limit(limit)
                .fetch(q.ID);
    }

    public Claim selectClaim(String id) {
        var q = T_KNOWLEDGE_FILE_CLEANUP.as("q");
        var e = T_KNOWLEDGE_DOCUMENT_SCHEDULE_EXEC.as("e");
        return dsl.select(q.ID, q.FILE_URL, q.EXEC_ID, q.ATTEMPTS.plus(1).as("attempt"))
                .from(q)
                .leftJoin(e).on(e.ID.eq(q.EXEC_ID))
                .where(cleanupQueueCondition(q, e))
                .and(q.ID.eq(id))
                .forUpdate()
                .of(q)
                .skipLocked()
                .fetchOne(r -> new Claim(
                        r.get(q.ID),
                        r.get(q.FILE_URL),
                        r.get(q.EXEC_ID),
                        r.get("attempt", Integer.class)));
    }

    public boolean isReferenced(String url) {
        return dsl.fetchExists(
                dsl.selectOne()
                        .from(T_KNOWLEDGE_DOCUMENT)
                        .where(T_KNOWLEDGE_DOCUMENT.FILE_URL.eq(url))
                        .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED)));
    }

    public void deferReferenced(String id, Date next) {
        dsl.update(T_KNOWLEDGE_FILE_CLEANUP)
                .set(T_KNOWLEDGE_FILE_CLEANUP.NEXT_ATTEMPT_TIME, JooqPgSupport.toLocalDateTime(next))
                .set(T_KNOWLEDGE_FILE_CLEANUP.LAST_ERROR, "文件仍被文档引用")
                .where(T_KNOWLEDGE_FILE_CLEANUP.ID.eq(id))
                .execute();
    }

    public void markDeleting(String id, int attempt, Date next) {
        dsl.update(T_KNOWLEDGE_FILE_CLEANUP)
                .set(T_KNOWLEDGE_FILE_CLEANUP.STATE, "deleting")
                .set(T_KNOWLEDGE_FILE_CLEANUP.ATTEMPTS, attempt)
                .set(T_KNOWLEDGE_FILE_CLEANUP.NEXT_ATTEMPT_TIME, JooqPgSupport.toLocalDateTime(next))
                .set(T_KNOWLEDGE_FILE_CLEANUP.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_FILE_CLEANUP.ID.eq(id))
                .execute();
    }

    public void finish(String id, int attempt, String state, Date next, String error) {
        dsl.update(T_KNOWLEDGE_FILE_CLEANUP)
                .set(T_KNOWLEDGE_FILE_CLEANUP.STATE, state)
                .set(T_KNOWLEDGE_FILE_CLEANUP.NEXT_ATTEMPT_TIME, JooqPgSupport.toLocalDateTime(next))
                .set(T_KNOWLEDGE_FILE_CLEANUP.LAST_ERROR, error)
                .set(T_KNOWLEDGE_FILE_CLEANUP.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_FILE_CLEANUP.ID.eq(id))
                .and(T_KNOWLEDGE_FILE_CLEANUP.STATE.eq("deleting"))
                .and(T_KNOWLEDGE_FILE_CLEANUP.ATTEMPTS.eq(attempt))
                .execute();
    }

    private Condition cleanupQueueCondition(
            com.documind.jooq.tables.TKnowledgeFileCleanup q,
            com.documind.jooq.tables.TKnowledgeDocumentScheduleExec e) {
        LocalDateTime now = LocalDateTime.now();
        Condition stagedExpired = e.ID.isNull()
                .and(q.DEADLINE.isNull().or(q.DEADLINE.le(now)))
                .or(e.STATUS.ne("running"))
                .or(e.DEADLINE.le(now));
        return q.NEXT_ATTEMPT_TIME.le(now)
                .and(q.STATE.in("pending", "deleting", "deleted")
                        .or(q.STATE.eq("staged").and(stagedExpired)));
    }

    public record Claim(String id, String url, String execId, int attempt) { }
}
