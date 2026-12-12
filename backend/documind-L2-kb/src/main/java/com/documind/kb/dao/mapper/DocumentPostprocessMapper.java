package com.documind.kb.dao.mapper;

import com.documind.foundation.database.JooqPgSupport;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static com.documind.jooq.Tables.T_DOCUMENT_POSTPROCESS;

@Repository
@RequiredArgsConstructor
public class DocumentPostprocessMapper {

    private final DSLContext dsl;

    public int plan(String id, String docId, String kbId, String taskId, long version, String config) {
        return dsl.insertInto(T_DOCUMENT_POSTPROCESS)
                .set(T_DOCUMENT_POSTPROCESS.ID, id)
                .set(T_DOCUMENT_POSTPROCESS.DOC_ID, docId)
                .set(T_DOCUMENT_POSTPROCESS.KB_ID, kbId)
                .set(T_DOCUMENT_POSTPROCESS.TASK_ID, taskId)
                .set(T_DOCUMENT_POSTPROCESS.PARSE_VERSION, version)
                .set(T_DOCUMENT_POSTPROCESS.CONFIG, JooqPgSupport.jsonb(config))
                .onConflict(T_DOCUMENT_POSTPROCESS.DOC_ID, T_DOCUMENT_POSTPROCESS.PARSE_VERSION)
                .doNothing()
                .execute();
    }

    public List<String> due() {
        LocalDateTime now = LocalDateTime.now();
        return dsl.select(T_DOCUMENT_POSTPROCESS.ID)
                .from(T_DOCUMENT_POSTPROCESS)
                .where(T_DOCUMENT_POSTPROCESS.STATUS.eq("pending").and(T_DOCUMENT_POSTPROCESS.AVAILABLE_AT.le(now))
                        .or(T_DOCUMENT_POSTPROCESS.STATUS.eq("running").and(T_DOCUMENT_POSTPROCESS.LEASE_UNTIL.lt(now))))
                .orderBy(T_DOCUMENT_POSTPROCESS.AVAILABLE_AT)
                .limit(5)
                .fetch(T_DOCUMENT_POSTPROCESS.ID);
    }

    public Map<String, Object> claim(String id, String token, int leaseSeconds) {
        LocalDateTime now = LocalDateTime.now();
        var record = dsl.update(T_DOCUMENT_POSTPROCESS)
                .set(T_DOCUMENT_POSTPROCESS.STATUS, "running")
                .set(T_DOCUMENT_POSTPROCESS.ATTEMPTS, T_DOCUMENT_POSTPROCESS.ATTEMPTS.plus(1))
                .set(T_DOCUMENT_POSTPROCESS.LEASE_TOKEN, token)
                .set(T_DOCUMENT_POSTPROCESS.LEASE_UNTIL, now.plusSeconds(leaseSeconds))
                .set(T_DOCUMENT_POSTPROCESS.UPDATE_TIME, now)
                .where(T_DOCUMENT_POSTPROCESS.ID.eq(id))
                .and(T_DOCUMENT_POSTPROCESS.STATUS.eq("pending").and(T_DOCUMENT_POSTPROCESS.AVAILABLE_AT.le(now))
                        .or(T_DOCUMENT_POSTPROCESS.STATUS.eq("running").and(T_DOCUMENT_POSTPROCESS.LEASE_UNTIL.lt(now))))
                .returning(
                        T_DOCUMENT_POSTPROCESS.ID,
                        T_DOCUMENT_POSTPROCESS.DOC_ID,
                        T_DOCUMENT_POSTPROCESS.KB_ID,
                        T_DOCUMENT_POSTPROCESS.TASK_ID,
                        T_DOCUMENT_POSTPROCESS.PARSE_VERSION,
                        T_DOCUMENT_POSTPROCESS.CONFIG.cast(String.class).as("config"),
                        T_DOCUMENT_POSTPROCESS.ATTEMPTS)
                .fetchOne();
        return record == null ? null : record.intoMap();
    }

    public int renew(String id, String token, int leaseSeconds) {
        LocalDateTime now = LocalDateTime.now();
        return dsl.update(T_DOCUMENT_POSTPROCESS)
                .set(T_DOCUMENT_POSTPROCESS.LEASE_UNTIL, now.plusSeconds(leaseSeconds))
                .set(T_DOCUMENT_POSTPROCESS.UPDATE_TIME, now)
                .where(T_DOCUMENT_POSTPROCESS.ID.eq(id))
                .and(T_DOCUMENT_POSTPROCESS.LEASE_TOKEN.eq(token))
                .and(T_DOCUMENT_POSTPROCESS.STATUS.eq("running"))
                .and(T_DOCUMENT_POSTPROCESS.LEASE_UNTIL.gt(now))
                .execute();
    }

    public int owns(String id, String token) {
        Integer count = dsl.selectCount()
                .from(T_DOCUMENT_POSTPROCESS)
                .where(T_DOCUMENT_POSTPROCESS.ID.eq(id))
                .and(T_DOCUMENT_POSTPROCESS.LEASE_TOKEN.eq(token))
                .and(T_DOCUMENT_POSTPROCESS.STATUS.eq("running"))
                .and(T_DOCUMENT_POSTPROCESS.LEASE_UNTIL.gt(LocalDateTime.now()))
                .fetchOne(0, Integer.class);
        return count == null ? 0 : count;
    }

    public int finish(String id, String token, String status, String error) {
        LocalDateTime now = LocalDateTime.now();
        return dsl.update(T_DOCUMENT_POSTPROCESS)
                .set(T_DOCUMENT_POSTPROCESS.STATUS, status)
                .set(T_DOCUMENT_POSTPROCESS.LEASE_TOKEN, (String) null)
                .set(T_DOCUMENT_POSTPROCESS.LEASE_UNTIL, (LocalDateTime) null)
                .set(T_DOCUMENT_POSTPROCESS.ERROR_MESSAGE, error)
                .set(T_DOCUMENT_POSTPROCESS.AVAILABLE_AT, now.plusSeconds(30))
                .set(T_DOCUMENT_POSTPROCESS.UPDATE_TIME, now)
                .where(T_DOCUMENT_POSTPROCESS.ID.eq(id))
                .and(T_DOCUMENT_POSTPROCESS.LEASE_TOKEN.eq(token))
                .and(T_DOCUMENT_POSTPROCESS.STATUS.eq("running"))
                .execute();
    }
}
