package com.documind.kb.dao.mapper;

import com.documind.foundation.database.IdGenerator;
import com.documind.jooq.tables.records.TKnowledgeDataSourceRecord;
import com.documind.kb.dao.entity.KnowledgeDataSourceDO;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;

import static com.documind.jooq.Tables.T_KNOWLEDGE_BASE;
import static com.documind.jooq.Tables.T_KNOWLEDGE_DATA_SOURCE;
import static com.documind.jooq.Tables.T_KNOWLEDGE_DATA_SOURCE_RUN;

@Repository
@RequiredArgsConstructor
public class KnowledgeDataSourceMapper {

    private static final short NOT_DELETED = (short) 0;

    private final DSLContext dsl;

    public List<String> due() {
        var source = T_KNOWLEDGE_DATA_SOURCE.as("source");
        var kb = T_KNOWLEDGE_BASE.as("kb");
        var run = T_KNOWLEDGE_DATA_SOURCE_RUN.as("run");
        return dsl.select(source.ID)
                .from(source)
                .join(kb).on(kb.ID.eq(source.KB_ID))
                .where(kb.DELETED.eq(NOT_DELETED))
                .and(kb.INIT_STATUS.eq("ready"))
                .and(source.PAUSED.eq(false))
                .and(source.NEXT_SYNC_AT.le(OffsetDateTime.now()))
                .andNotExists(
                        dsl.selectOne()
                                .from(run)
                                .where(run.SOURCE_ID.eq(source.ID))
                                .and(run.STATUS.in("queued", "running")))
                .orderBy(source.NEXT_SYNC_AT, source.ID)
                .limit(20)
                .fetch(source.ID);
    }

    public KnowledgeDataSourceDO selectById(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_DATA_SOURCE)
                .where(T_KNOWLEDGE_DATA_SOURCE.ID.eq(id))
                .fetchOne(this::toDO);
    }

    public KnowledgeDataSourceDO selectByIdForUpdate(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_DATA_SOURCE)
                .where(T_KNOWLEDGE_DATA_SOURCE.ID.eq(id))
                .forUpdate()
                .fetchOne(this::toDO);
    }

    public KnowledgeDataSourceDO findByKbAndId(String kbId, String id) {
        return dsl.selectFrom(T_KNOWLEDGE_DATA_SOURCE)
                .where(T_KNOWLEDGE_DATA_SOURCE.KB_ID.eq(kbId))
                .and(T_KNOWLEDGE_DATA_SOURCE.ID.eq(id))
                .fetchOne(this::toDO);
    }

    public KnowledgeDataSourceDO findByKbAndIdForUpdate(String kbId, String id) {
        return dsl.selectFrom(T_KNOWLEDGE_DATA_SOURCE)
                .where(T_KNOWLEDGE_DATA_SOURCE.KB_ID.eq(kbId))
                .and(T_KNOWLEDGE_DATA_SOURCE.ID.eq(id))
                .forUpdate()
                .fetchOne(this::toDO);
    }

    public List<KnowledgeDataSourceDO> listByKbId(String kbId) {
        return dsl.selectFrom(T_KNOWLEDGE_DATA_SOURCE)
                .where(T_KNOWLEDGE_DATA_SOURCE.KB_ID.eq(kbId))
                .orderBy(T_KNOWLEDGE_DATA_SOURCE.CREATE_TIME.desc(), T_KNOWLEDGE_DATA_SOURCE.ID.desc())
                .fetch(this::toDO);
    }

    public int insert(KnowledgeDataSourceDO source) {
        if (source.getId() == null) {
            source.setId(IdGenerator.nextIdStr());
        }
        if (source.getCreateTime() == null) {
            source.setCreateTime(OffsetDateTime.now());
        }
        return dsl.insertInto(T_KNOWLEDGE_DATA_SOURCE)
                .set(T_KNOWLEDGE_DATA_SOURCE.ID, source.getId())
                .set(T_KNOWLEDGE_DATA_SOURCE.KB_ID, source.getKbId())
                .set(T_KNOWLEDGE_DATA_SOURCE.NAME, source.getName())
                .set(T_KNOWLEDGE_DATA_SOURCE.KIND, source.getKind())
                .set(T_KNOWLEDGE_DATA_SOURCE.ADDRESSES, source.getAddresses())
                .set(T_KNOWLEDGE_DATA_SOURCE.INTERVAL_MINUTES, source.getIntervalMinutes())
                .set(T_KNOWLEDGE_DATA_SOURCE.PAUSED, source.getPaused())
                .set(T_KNOWLEDGE_DATA_SOURCE.NEXT_SYNC_AT, source.getNextSyncAt())
                .set(T_KNOWLEDGE_DATA_SOURCE.CREATE_TIME, source.getCreateTime())
                .execute();
    }

    public int updateSettings(String kbId, String id, String name, String kind, String addresses,
                              Integer intervalMinutes, Boolean paused, OffsetDateTime nextSyncAt) {
        return dsl.update(T_KNOWLEDGE_DATA_SOURCE)
                .set(T_KNOWLEDGE_DATA_SOURCE.NAME, name)
                .set(T_KNOWLEDGE_DATA_SOURCE.KIND, kind)
                .set(T_KNOWLEDGE_DATA_SOURCE.ADDRESSES, addresses)
                .set(T_KNOWLEDGE_DATA_SOURCE.INTERVAL_MINUTES, intervalMinutes)
                .set(T_KNOWLEDGE_DATA_SOURCE.PAUSED, paused)
                .set(T_KNOWLEDGE_DATA_SOURCE.NEXT_SYNC_AT, nextSyncAt)
                .where(T_KNOWLEDGE_DATA_SOURCE.ID.eq(id))
                .and(T_KNOWLEDGE_DATA_SOURCE.KB_ID.eq(kbId))
                .execute();
    }

    public int updateNextSyncAt(String id, OffsetDateTime nextSyncAt) {
        return dsl.update(T_KNOWLEDGE_DATA_SOURCE)
                .set(T_KNOWLEDGE_DATA_SOURCE.NEXT_SYNC_AT, nextSyncAt)
                .where(T_KNOWLEDGE_DATA_SOURCE.ID.eq(id))
                .execute();
    }

    public int deleteById(String id) {
        return dsl.deleteFrom(T_KNOWLEDGE_DATA_SOURCE)
                .where(T_KNOWLEDGE_DATA_SOURCE.ID.eq(id))
                .execute();
    }

    private KnowledgeDataSourceDO toDO(TKnowledgeDataSourceRecord r) {
        KnowledgeDataSourceDO d = new KnowledgeDataSourceDO();
        d.setId(r.getId());
        d.setKbId(r.getKbId());
        d.setName(r.getName());
        d.setKind(r.getKind());
        d.setAddresses(r.getAddresses());
        d.setIntervalMinutes(r.getIntervalMinutes());
        d.setPaused(r.getPaused());
        d.setNextSyncAt(r.getNextSyncAt());
        d.setCreateTime(r.getCreateTime());
        return d;
    }
}
