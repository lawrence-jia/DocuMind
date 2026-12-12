package com.documind.kb.dao.mapper;

import com.documind.foundation.database.JooqPgSupport;
import com.documind.jooq.tables.records.TDocumentImageTaskRecord;
import com.documind.kb.multimodal.ImageTask;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

import static com.documind.jooq.Tables.T_DOCUMENT_IMAGE_TASK;

@Repository
@RequiredArgsConstructor
public class DocumentImageTaskMapper {

    private final DSLContext dsl;

    public void insert(ImageTask t) {
        dsl.insertInto(
                        T_DOCUMENT_IMAGE_TASK,
                        T_DOCUMENT_IMAGE_TASK.ID,
                        T_DOCUMENT_IMAGE_TASK.DOC_ID,
                        T_DOCUMENT_IMAGE_TASK.KB_ID,
                        T_DOCUMENT_IMAGE_TASK.TASK_ID,
                        T_DOCUMENT_IMAGE_TASK.PARSE_VERSION,
                        T_DOCUMENT_IMAGE_TASK.PARENT_CHUNK_ID,
                        T_DOCUMENT_IMAGE_TASK.IMAGE_REF,
                        T_DOCUMENT_IMAGE_TASK.IMAGE_KEY,
                        T_DOCUMENT_IMAGE_TASK.SOURCE_TYPE,
                        T_DOCUMENT_IMAGE_TASK.SOURCE_LOCATORS,
                        T_DOCUMENT_IMAGE_TASK.CACHED_OCR,
                        T_DOCUMENT_IMAGE_TASK.OCR_ENABLED,
                        T_DOCUMENT_IMAGE_TASK.OCR_LANGUAGE,
                        T_DOCUMENT_IMAGE_TASK.MODEL_ID)
                .values(
                        DSL.val(t.getId()),
                        DSL.val(t.getDocId()),
                        DSL.val(t.getKbId()),
                        DSL.val(t.getTaskId()),
                        DSL.val(t.getParseVersion()),
                        DSL.val(t.getParentChunkId()),
                        DSL.val(t.getImageRef()),
                        DSL.field("encode(sha256(convert_to({0},'UTF8')),'hex')", String.class, DSL.val(t.getImageRef())),
                        DSL.val(t.getSourceType()),
                        DSL.val(JooqPgSupport.jsonb(t.getSourceLocators())),
                        DSL.val(t.getCachedOcr()),
                        DSL.val(t.getOcrEnabled()),
                        DSL.val(t.getOcrLanguage()),
                        DSL.val(t.getModelId()))
                .onConflict(
                        T_DOCUMENT_IMAGE_TASK.DOC_ID,
                        T_DOCUMENT_IMAGE_TASK.PARSE_VERSION,
                        T_DOCUMENT_IMAGE_TASK.IMAGE_KEY)
                .doNothing()
                .execute();
    }

    public List<ImageTask> due() {
        LocalDateTime now = LocalDateTime.now();
        return dsl.selectFrom(T_DOCUMENT_IMAGE_TASK)
                .where(T_DOCUMENT_IMAGE_TASK.DISPATCHED_AT.isNull()
                        .or(T_DOCUMENT_IMAGE_TASK.DISPATCHED_AT.lt(now.minusSeconds(30))))
                .and(T_DOCUMENT_IMAGE_TASK.STATUS.eq("pending").and(T_DOCUMENT_IMAGE_TASK.AVAILABLE_AT.le(now))
                        .or(T_DOCUMENT_IMAGE_TASK.STATUS.eq("running").and(T_DOCUMENT_IMAGE_TASK.LEASE_UNTIL.lt(now))))
                .orderBy(T_DOCUMENT_IMAGE_TASK.AVAILABLE_AT, T_DOCUMENT_IMAGE_TASK.ID)
                .limit(20)
                .fetch(this::toTask);
    }

    public int dispatched(String id) {
        return dsl.update(T_DOCUMENT_IMAGE_TASK)
                .set(T_DOCUMENT_IMAGE_TASK.DISPATCHED_AT, LocalDateTime.now())
                .where(T_DOCUMENT_IMAGE_TASK.ID.eq(id))
                .and(T_DOCUMENT_IMAGE_TASK.STATUS.in("pending", "running"))
                .execute();
    }

    public ImageTask find(String id) {
        return dsl.selectFrom(T_DOCUMENT_IMAGE_TASK)
                .where(T_DOCUMENT_IMAGE_TASK.ID.eq(id))
                .fetchOne(this::toTask);
    }

    public ImageTask lock(String id) {
        return dsl.selectFrom(T_DOCUMENT_IMAGE_TASK)
                .where(T_DOCUMENT_IMAGE_TASK.ID.eq(id))
                .forUpdate()
                .fetchOne(this::toTask);
    }

    public int claim(String id, String token, int seconds) {
        LocalDateTime now = LocalDateTime.now();
        return dsl.update(T_DOCUMENT_IMAGE_TASK)
                .set(T_DOCUMENT_IMAGE_TASK.STATUS, "running")
                .set(T_DOCUMENT_IMAGE_TASK.ATTEMPTS, T_DOCUMENT_IMAGE_TASK.ATTEMPTS.plus(1))
                .set(T_DOCUMENT_IMAGE_TASK.LEASE_TOKEN, token)
                .set(T_DOCUMENT_IMAGE_TASK.LEASE_UNTIL, now.plusSeconds(seconds))
                .set(T_DOCUMENT_IMAGE_TASK.UPDATE_TIME, now)
                .where(T_DOCUMENT_IMAGE_TASK.ID.eq(id))
                .and(T_DOCUMENT_IMAGE_TASK.STATUS.eq("pending").and(T_DOCUMENT_IMAGE_TASK.AVAILABLE_AT.le(now))
                        .or(T_DOCUMENT_IMAGE_TASK.STATUS.eq("running").and(T_DOCUMENT_IMAGE_TASK.LEASE_UNTIL.lt(now))))
                .execute();
    }

    public int finish(ImageTask t, String state, String error, String result) {
        return dsl.update(T_DOCUMENT_IMAGE_TASK)
                .set(T_DOCUMENT_IMAGE_TASK.STATUS, state)
                .set(T_DOCUMENT_IMAGE_TASK.ERROR_MESSAGE, error)
                .set(T_DOCUMENT_IMAGE_TASK.RESULT_JSON, JooqPgSupport.jsonb(result))
                .set(T_DOCUMENT_IMAGE_TASK.LEASE_UNTIL, (LocalDateTime) null)
                .set(T_DOCUMENT_IMAGE_TASK.UPDATE_TIME, LocalDateTime.now())
                .where(T_DOCUMENT_IMAGE_TASK.ID.eq(t.getId()))
                .and(T_DOCUMENT_IMAGE_TASK.STATUS.eq("running"))
                .and(T_DOCUMENT_IMAGE_TASK.LEASE_TOKEN.eq(t.getLeaseToken()))
                .execute();
    }

    public int retry(ImageTask t, String error) {
        LocalDateTime now = LocalDateTime.now();
        return dsl.update(T_DOCUMENT_IMAGE_TASK)
                .set(T_DOCUMENT_IMAGE_TASK.STATUS, "pending")
                .set(T_DOCUMENT_IMAGE_TASK.DISPATCHED_AT, (LocalDateTime) null)
                .set(T_DOCUMENT_IMAGE_TASK.ERROR_MESSAGE, error)
                .set(T_DOCUMENT_IMAGE_TASK.LEASE_UNTIL, (LocalDateTime) null)
                .set(T_DOCUMENT_IMAGE_TASK.AVAILABLE_AT, DSL.field(
                        "CURRENT_TIMESTAMP + LEAST(60, attempts * 5) * INTERVAL '1 second'",
                        LocalDateTime.class))
                .set(T_DOCUMENT_IMAGE_TASK.UPDATE_TIME, now)
                .where(T_DOCUMENT_IMAGE_TASK.ID.eq(t.getId()))
                .and(T_DOCUMENT_IMAGE_TASK.STATUS.eq("running"))
                .and(T_DOCUMENT_IMAGE_TASK.LEASE_TOKEN.eq(t.getLeaseToken()))
                .execute();
    }

    public int unfinished(String doc, long version) {
        Integer count = dsl.selectCount()
                .from(T_DOCUMENT_IMAGE_TASK)
                .where(T_DOCUMENT_IMAGE_TASK.DOC_ID.eq(doc))
                .and(T_DOCUMENT_IMAGE_TASK.PARSE_VERSION.eq(version))
                .and(T_DOCUMENT_IMAGE_TASK.STATUS.in("pending", "running"))
                .fetchOne(0, Integer.class);
        return count == null ? 0 : count;
    }

    public int failures(String doc, long version) {
        Integer count = dsl.selectCount()
                .from(T_DOCUMENT_IMAGE_TASK)
                .where(T_DOCUMENT_IMAGE_TASK.DOC_ID.eq(doc))
                .and(T_DOCUMENT_IMAGE_TASK.PARSE_VERSION.eq(version))
                .and(T_DOCUMENT_IMAGE_TASK.STATUS.eq("failed"))
                .fetchOne(0, Integer.class);
        return count == null ? 0 : count;
    }

    public int cancelVersion(String doc, long version) {
        return dsl.update(T_DOCUMENT_IMAGE_TASK)
                .set(T_DOCUMENT_IMAGE_TASK.STATUS, "cancelled")
                .set(T_DOCUMENT_IMAGE_TASK.LEASE_TOKEN, (String) null)
                .set(T_DOCUMENT_IMAGE_TASK.LEASE_UNTIL, (LocalDateTime) null)
                .set(T_DOCUMENT_IMAGE_TASK.UPDATE_TIME, LocalDateTime.now())
                .where(T_DOCUMENT_IMAGE_TASK.DOC_ID.eq(doc))
                .and(T_DOCUMENT_IMAGE_TASK.PARSE_VERSION.eq(version))
                .and(T_DOCUMENT_IMAGE_TASK.STATUS.in("pending", "running"))
                .execute();
    }

    public void cancelDocument(String doc) {
        dsl.update(T_DOCUMENT_IMAGE_TASK)
                .set(T_DOCUMENT_IMAGE_TASK.STATUS, "cancelled")
                .set(T_DOCUMENT_IMAGE_TASK.LEASE_UNTIL, (LocalDateTime) null)
                .set(T_DOCUMENT_IMAGE_TASK.UPDATE_TIME, LocalDateTime.now())
                .where(T_DOCUMENT_IMAGE_TASK.DOC_ID.eq(doc))
                .and(T_DOCUMENT_IMAGE_TASK.STATUS.in("pending", "running"))
                .execute();
    }

    public List<ImageTask> forDocument(String doc) {
        return dsl.selectFrom(T_DOCUMENT_IMAGE_TASK)
                .where(T_DOCUMENT_IMAGE_TASK.DOC_ID.eq(doc))
                .orderBy(T_DOCUMENT_IMAGE_TASK.PARSE_VERSION.desc(), T_DOCUMENT_IMAGE_TASK.ID)
                .limit(500)
                .fetch(this::toTask);
    }

    private ImageTask toTask(TDocumentImageTaskRecord r) {
        ImageTask t = new ImageTask();
        t.setId(r.getId());
        t.setDocId(r.getDocId());
        t.setKbId(r.getKbId());
        t.setTaskId(r.getTaskId());
        t.setParseVersion(r.getParseVersion());
        t.setParentChunkId(r.getParentChunkId());
        t.setImageRef(r.getImageRef());
        t.setSourceType(r.getSourceType());
        t.setSourceLocators(JooqPgSupport.jsonbString(r.getSourceLocators()));
        t.setCachedOcr(r.getCachedOcr());
        t.setOcrEnabled(r.getOcrEnabled());
        t.setOcrLanguage(r.getOcrLanguage());
        t.setModelId(r.getModelId());
        t.setStatus(r.getStatus());
        t.setAttempts(r.getAttempts());
        t.setDispatchedAt(JooqPgSupport.toDate(r.getDispatchedAt()));
        t.setAvailableAt(JooqPgSupport.toDate(r.getAvailableAt()));
        t.setLeaseToken(r.getLeaseToken());
        t.setLeaseUntil(JooqPgSupport.toDate(r.getLeaseUntil()));
        t.setErrorMessage(r.getErrorMessage());
        t.setResultJson(JooqPgSupport.jsonbString(r.getResultJson()));
        t.setCreateTime(JooqPgSupport.toDate(r.getCreateTime()));
        t.setUpdateTime(JooqPgSupport.toDate(r.getUpdateTime()));
        return t;
    }
}
