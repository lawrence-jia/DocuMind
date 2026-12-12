package com.documind.kb.dao.mapper;

import com.documind.foundation.database.IdGenerator;
import com.documind.jooq.tables.records.TKnowledgeDataSourceRunRecord;
import com.documind.kb.dao.entity.KnowledgeDataSourceRunDO;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;

import static com.documind.jooq.Tables.T_KNOWLEDGE_DATA_SOURCE_RUN;

@Repository
@RequiredArgsConstructor
public class KnowledgeDataSourceRunMapper {

    private final DSLContext dsl;

    public int expireInterrupted() {
        return dsl.update(T_KNOWLEDGE_DATA_SOURCE_RUN)
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.STATUS, "failed")
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.FINISHED_AT, OffsetDateTime.now())
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.MESSAGE, "同步执行超时，已结束本次运行")
                .where(T_KNOWLEDGE_DATA_SOURCE_RUN.STATUS.eq("running"))
                .and(T_KNOWLEDGE_DATA_SOURCE_RUN.STARTED_AT.lt(OffsetDateTime.now().minusHours(2)))
                .execute();
    }

    public KnowledgeDataSourceRunDO selectById(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_DATA_SOURCE_RUN)
                .where(T_KNOWLEDGE_DATA_SOURCE_RUN.ID.eq(id))
                .fetchOne(this::toDO);
    }

    public List<KnowledgeDataSourceRunDO> listQueued(int limit) {
        return dsl.selectFrom(T_KNOWLEDGE_DATA_SOURCE_RUN)
                .where(T_KNOWLEDGE_DATA_SOURCE_RUN.STATUS.eq("queued"))
                .orderBy(T_KNOWLEDGE_DATA_SOURCE_RUN.CREATE_TIME.asc(), T_KNOWLEDGE_DATA_SOURCE_RUN.ID.asc())
                .limit(limit)
                .fetch(this::toDO);
    }

    public List<KnowledgeDataSourceRunDO> listRecentBySource(String sourceId, int limit) {
        return dsl.selectFrom(T_KNOWLEDGE_DATA_SOURCE_RUN)
                .where(T_KNOWLEDGE_DATA_SOURCE_RUN.SOURCE_ID.eq(sourceId))
                .orderBy(T_KNOWLEDGE_DATA_SOURCE_RUN.CREATE_TIME.desc(), T_KNOWLEDGE_DATA_SOURCE_RUN.ID.desc())
                .limit(limit)
                .fetch(this::toDO);
    }

    public boolean existsActiveBySource(String sourceId) {
        return dsl.fetchExists(
                dsl.selectOne()
                        .from(T_KNOWLEDGE_DATA_SOURCE_RUN)
                        .where(T_KNOWLEDGE_DATA_SOURCE_RUN.SOURCE_ID.eq(sourceId))
                        .and(T_KNOWLEDGE_DATA_SOURCE_RUN.STATUS.in("queued", "running")));
    }

    public int claimQueued(String id, OffsetDateTime startedAt) {
        return dsl.update(T_KNOWLEDGE_DATA_SOURCE_RUN)
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.STATUS, "running")
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.STARTED_AT, startedAt)
                .where(T_KNOWLEDGE_DATA_SOURCE_RUN.ID.eq(id))
                .and(T_KNOWLEDGE_DATA_SOURCE_RUN.STATUS.eq("queued"))
                .execute();
    }

    public int finishRun(String id, String status, int imported, int updated, int skipped, int failed, String message) {
        return dsl.update(T_KNOWLEDGE_DATA_SOURCE_RUN)
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.STATUS, status)
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.FINISHED_AT, OffsetDateTime.now())
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.IMPORTED, imported)
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.UPDATED, updated)
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.SKIPPED, skipped)
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.FAILED, failed)
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.MESSAGE, message)
                .where(T_KNOWLEDGE_DATA_SOURCE_RUN.ID.eq(id))
                .and(T_KNOWLEDGE_DATA_SOURCE_RUN.STATUS.eq("running"))
                .execute();
    }

    public int cancelQueued(String id, String message) {
        return dsl.update(T_KNOWLEDGE_DATA_SOURCE_RUN)
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.STATUS, "cancelled")
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.FINISHED_AT, OffsetDateTime.now())
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.MESSAGE, message)
                .where(T_KNOWLEDGE_DATA_SOURCE_RUN.ID.eq(id))
                .and(T_KNOWLEDGE_DATA_SOURCE_RUN.STATUS.eq("queued"))
                .execute();
    }

    public int insert(KnowledgeDataSourceRunDO run) {
        if (run.getId() == null) {
            run.setId(IdGenerator.nextIdStr());
        }
        if (run.getCreateTime() == null) {
            run.setCreateTime(OffsetDateTime.now());
        }
        return dsl.insertInto(T_KNOWLEDGE_DATA_SOURCE_RUN)
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.ID, run.getId())
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.SOURCE_ID, run.getSourceId())
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.TRIGGER, run.getTrigger())
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.STATUS, run.getStatus())
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.CREATE_TIME, run.getCreateTime())
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.STARTED_AT, run.getStartedAt())
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.FINISHED_AT, run.getFinishedAt())
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.IMPORTED, run.getImported())
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.UPDATED, run.getUpdated())
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.SKIPPED, run.getSkipped())
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.FAILED, run.getFailed())
                .set(T_KNOWLEDGE_DATA_SOURCE_RUN.MESSAGE, run.getMessage())
                .execute();
    }

    private KnowledgeDataSourceRunDO toDO(TKnowledgeDataSourceRunRecord r) {
        KnowledgeDataSourceRunDO d = new KnowledgeDataSourceRunDO();
        d.setId(r.getId());
        d.setSourceId(r.getSourceId());
        d.setTrigger(r.getTrigger());
        d.setStatus(r.getStatus());
        d.setCreateTime(r.getCreateTime());
        d.setStartedAt(r.getStartedAt());
        d.setFinishedAt(r.getFinishedAt());
        d.setImported(r.getImported());
        d.setUpdated(r.getUpdated());
        d.setSkipped(r.getSkipped());
        d.setFailed(r.getFailed());
        d.setMessage(r.getMessage());
        return d;
    }
}
