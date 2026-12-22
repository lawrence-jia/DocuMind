package com.documind.kb.dao.mapper;

import com.documind.foundation.database.IdGenerator;
import com.documind.foundation.database.JooqPgSupport;
import com.documind.foundation.database.PageResult;
import com.documind.jooq.tables.records.TKnowledgeBaseRecord;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import lombok.RequiredArgsConstructor;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;

import static com.documind.jooq.Tables.T_KNOWLEDGE_BASE;
import static com.documind.jooq.Tables.T_KNOWLEDGE_CHUNK;
import static com.documind.jooq.Tables.T_KNOWLEDGE_VECTOR;

@Repository
@RequiredArgsConstructor
public class KnowledgeBaseMapper {

    private static final short NOT_DELETED = (short) 0;
    private static final short DELETED = (short) 1;

    private final DSLContext dsl;

    public KnowledgeBaseDO selectById(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_BASE)
                .where(T_KNOWLEDGE_BASE.ID.eq(id))
                .and(T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED))
                .fetchOne(this::toDO);
    }

    public KnowledgeBaseDO lockById(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_BASE)
                .where(T_KNOWLEDGE_BASE.ID.eq(id))
                .and(T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED))
                .forUpdate()
                .fetchOne(this::toDO);
    }

    public KnowledgeBaseDO selectByIdAndStatus(String id, String initStatus) {
        return dsl.selectFrom(T_KNOWLEDGE_BASE)
                .where(T_KNOWLEDGE_BASE.ID.eq(id))
                .and(T_KNOWLEDGE_BASE.INIT_STATUS.eq(initStatus))
                .and(T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED))
                .fetchOne(this::toDO);
    }

    public KnowledgeBaseDO selectByIdAndReady(String id) {
        return selectByIdAndStatus(id, "ready");
    }

    public KnowledgeBaseDO selectIncludingDeleted(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_BASE)
                .where(T_KNOWLEDGE_BASE.ID.eq(id))
                .fetchOne(this::toDO);
    }

    public List<KnowledgeBaseDO> listAllActive() {
        return dsl.selectFrom(T_KNOWLEDGE_BASE)
                .where(T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED))
                .orderBy(T_KNOWLEDGE_BASE.CREATE_TIME.desc(), T_KNOWLEDGE_BASE.ID.desc())
                .fetch(this::toDO);
    }

    public List<KnowledgeBaseDO> listReady() {
        return dsl.selectFrom(T_KNOWLEDGE_BASE)
                .where(T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED))
                .and(T_KNOWLEDGE_BASE.INIT_STATUS.eq("ready"))
                .orderBy(T_KNOWLEDGE_BASE.CREATE_TIME.desc(), T_KNOWLEDGE_BASE.ID.desc())
                .fetch(this::toDO);
    }

    public List<KnowledgeBaseDO> listByIdsAndReady(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return dsl.selectFrom(T_KNOWLEDGE_BASE)
                .where(T_KNOWLEDGE_BASE.ID.in(ids))
                .and(T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED))
                .and(T_KNOWLEDGE_BASE.INIT_STATUS.eq("ready"))
                .fetch(this::toDO);
    }

    public List<KnowledgeBaseDO> listByIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return dsl.selectFrom(T_KNOWLEDGE_BASE)
                .where(T_KNOWLEDGE_BASE.ID.in(ids))
                .and(T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED))
                .fetch(this::toDO);
    }

    public PageResult<KnowledgeBaseDO> findPage(long current, long size, String name) {
        Condition cond = T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED);
        if (name != null) {
            cond = cond.and(T_KNOWLEDGE_BASE.NAME.contains(name));
        }
        Long total = dsl.selectCount().from(T_KNOWLEDGE_BASE).where(cond).fetchOne(0, Long.class);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return PageResult.empty(current, size);
        }
        long offset = (current - 1L) * size;
        List<KnowledgeBaseDO> records = dsl.selectFrom(T_KNOWLEDGE_BASE)
                .where(cond)
                .orderBy(T_KNOWLEDGE_BASE.UPDATE_TIME.desc(), T_KNOWLEDGE_BASE.ID.desc())
                .limit(size)
                .offset(offset)
                .fetch(this::toDO);
        return PageResult.of(records, totalCount, current, size);
    }

    public boolean existsActiveName(String name, String excludingId) {
        Condition cond = T_KNOWLEDGE_BASE.NAME.eq(name).and(T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED));
        if (excludingId != null) {
            cond = cond.and(T_KNOWLEDGE_BASE.ID.ne(excludingId));
        }
        return dsl.fetchExists(dsl.selectOne().from(T_KNOWLEDGE_BASE).where(cond));
    }

    public int insert(KnowledgeBaseDO kb) {
        if (kb.getId() == null) {
            kb.setId(IdGenerator.nextIdStr());
        }
        LocalDateTime now = LocalDateTime.now();
        if (kb.getCreateTime() == null) {
            kb.setCreateTime(JooqPgSupport.toDate(now));
        }
        if (kb.getUpdateTime() == null) {
            kb.setUpdateTime(JooqPgSupport.toDate(now));
        }
        if (kb.getDeleted() == null) {
            kb.setDeleted(0);
        }
        return dsl.insertInto(T_KNOWLEDGE_BASE)
                .set(T_KNOWLEDGE_BASE.ID, kb.getId())
                .set(T_KNOWLEDGE_BASE.NAME, kb.getName())
                .set(T_KNOWLEDGE_BASE.EMBEDDING_MODEL, kb.getEmbeddingModel())
                .set(T_KNOWLEDGE_BASE.VECTOR_ENABLED, kb.getVectorEnabled())
                .set(T_KNOWLEDGE_BASE.KEYWORD_ENABLED, kb.getKeywordEnabled())
                .set(T_KNOWLEDGE_BASE.FALLBACK_POLICY, kb.getFallbackPolicy())
                .set(T_KNOWLEDGE_BASE.STORAGE_SCOPE_ID,
                        JooqPgSupport.insertValueOrDefault(T_KNOWLEDGE_BASE.STORAGE_SCOPE_ID, kb.getStorageScopeId()))
                .set(T_KNOWLEDGE_BASE.ENRICHMENT_CONFIG, JooqPgSupport.jsonb(kb.getEnrichmentConfig()))
                .set(T_KNOWLEDGE_BASE.COLLECTION_NAME, kb.getCollectionName())
                .set(T_KNOWLEDGE_BASE.INIT_STATUS, kb.getInitStatus())
                .set(T_KNOWLEDGE_BASE.INIT_ERROR, kb.getInitError())
                .set(T_KNOWLEDGE_BASE.NEXT_INIT_TIME, JooqPgSupport.toLocalDateTime(kb.getNextInitTime()))
                .set(T_KNOWLEDGE_BASE.CREATED_BY, kb.getCreatedBy())
                .set(T_KNOWLEDGE_BASE.UPDATED_BY, kb.getUpdatedBy())
                .set(T_KNOWLEDGE_BASE.CREATE_TIME, JooqPgSupport.toLocalDateTime(kb.getCreateTime()))
                .set(T_KNOWLEDGE_BASE.UPDATE_TIME, JooqPgSupport.toLocalDateTime(kb.getUpdateTime()))
                .set(T_KNOWLEDGE_BASE.DELETED, kb.getDeleted().shortValue())
                .execute();
    }

    public int updateById(KnowledgeBaseDO kb) {
        LocalDateTime updateTime = kb.getUpdateTime() != null
                ? JooqPgSupport.toLocalDateTime(kb.getUpdateTime())
                : LocalDateTime.now();
        return dsl.update(T_KNOWLEDGE_BASE)
                .set(T_KNOWLEDGE_BASE.NAME, kb.getName())
                .set(T_KNOWLEDGE_BASE.EMBEDDING_MODEL, kb.getEmbeddingModel())
                .set(T_KNOWLEDGE_BASE.VECTOR_ENABLED, kb.getVectorEnabled())
                .set(T_KNOWLEDGE_BASE.KEYWORD_ENABLED, kb.getKeywordEnabled())
                .set(T_KNOWLEDGE_BASE.FALLBACK_POLICY, kb.getFallbackPolicy())
                .set(T_KNOWLEDGE_BASE.STORAGE_SCOPE_ID, kb.getStorageScopeId())
                .set(T_KNOWLEDGE_BASE.ENRICHMENT_CONFIG, JooqPgSupport.jsonb(kb.getEnrichmentConfig()))
                .set(T_KNOWLEDGE_BASE.INIT_STATUS, kb.getInitStatus())
                .set(T_KNOWLEDGE_BASE.INIT_ERROR, kb.getInitError())
                .set(T_KNOWLEDGE_BASE.NEXT_INIT_TIME, JooqPgSupport.toLocalDateTime(kb.getNextInitTime()))
                .set(T_KNOWLEDGE_BASE.UPDATED_BY, kb.getUpdatedBy())
                .set(T_KNOWLEDGE_BASE.UPDATE_TIME, updateTime)
                .where(T_KNOWLEDGE_BASE.ID.eq(kb.getId()))
                .and(T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int softDelete(String id, String updatedBy) {
        return dsl.update(T_KNOWLEDGE_BASE)
                .set(T_KNOWLEDGE_BASE.DELETED, DELETED)
                .set(T_KNOWLEDGE_BASE.UPDATED_BY, updatedBy)
                .set(T_KNOWLEDGE_BASE.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_BASE.ID.eq(id))
                .and(T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int deleteById(String id) {
        return dsl.update(T_KNOWLEDGE_BASE)
                .set(T_KNOWLEDGE_BASE.DELETED, DELETED)
                .set(T_KNOWLEDGE_BASE.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_BASE.ID.eq(id))
                .and(T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public long countReservedCollection(String name) {
        Long count = dsl.selectCount()
                .from(T_KNOWLEDGE_BASE)
                .where(T_KNOWLEDGE_BASE.COLLECTION_NAME.eq(name))
                .fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    public boolean hasIndexedData(String kbId, String collection) {
        return dsl.fetchExists(
                        dsl.selectOne()
                                .from(T_KNOWLEDGE_CHUNK)
                                .where(T_KNOWLEDGE_CHUNK.KB_ID.eq(kbId))
                                .and(T_KNOWLEDGE_CHUNK.DELETED.eq(NOT_DELETED)))
                || dsl.fetchExists(
                        dsl.selectOne()
                                .from(T_KNOWLEDGE_VECTOR)
                                .where(T_KNOWLEDGE_VECTOR.COLLECTION_NAME.eq(collection)));
    }

    public List<String> selectDueInitialization() {
        return dsl.select(T_KNOWLEDGE_BASE.ID)
                .from(T_KNOWLEDGE_BASE)
                .where(dueInitializationCondition())
                .orderBy(T_KNOWLEDGE_BASE.NEXT_INIT_TIME)
                .limit(20)
                .fetch(T_KNOWLEDGE_BASE.ID);
    }

    public int claimInitialization(String id, Date lease) {
        return dsl.update(T_KNOWLEDGE_BASE)
                .set(T_KNOWLEDGE_BASE.INIT_STATUS, "initializing")
                .set(T_KNOWLEDGE_BASE.INIT_ERROR, (String) null)
                .set(T_KNOWLEDGE_BASE.NEXT_INIT_TIME, JooqPgSupport.toLocalDateTime(lease))
                .set(T_KNOWLEDGE_BASE.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_BASE.ID.eq(id))
                .and(dueInitializationCondition())
                .execute();
    }

    public void finishInitialization(String id, Date lease, String status, String error, Date next) {
        dsl.update(T_KNOWLEDGE_BASE)
                .set(T_KNOWLEDGE_BASE.INIT_STATUS, status)
                .set(T_KNOWLEDGE_BASE.INIT_ERROR, error)
                .set(T_KNOWLEDGE_BASE.NEXT_INIT_TIME, JooqPgSupport.toLocalDateTime(next))
                .set(T_KNOWLEDGE_BASE.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_BASE.ID.eq(id))
                .and(T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED))
                .and(T_KNOWLEDGE_BASE.INIT_STATUS.eq("initializing"))
                .and(T_KNOWLEDGE_BASE.NEXT_INIT_TIME.eq(JooqPgSupport.toLocalDateTime(lease)))
                .execute();
    }

    private Condition dueInitializationCondition() {
        return T_KNOWLEDGE_BASE.DELETED.eq(NOT_DELETED)
                .and(T_KNOWLEDGE_BASE.INIT_STATUS.in("initializing", "failed"))
                .and(T_KNOWLEDGE_BASE.NEXT_INIT_TIME.le(LocalDateTime.now()));
    }

    private KnowledgeBaseDO toDO(TKnowledgeBaseRecord r) {
        return KnowledgeBaseDO.builder()
                .id(r.getId())
                .name(r.getName())
                .embeddingModel(r.getEmbeddingModel())
                .vectorEnabled(r.getVectorEnabled())
                .keywordEnabled(r.getKeywordEnabled())
                .fallbackPolicy(r.getFallbackPolicy())
                .storageScopeId(r.getStorageScopeId())
                .enrichmentConfig(JooqPgSupport.jsonbString(r.getEnrichmentConfig()))
                .collectionName(r.getCollectionName())
                .initStatus(r.getInitStatus())
                .initError(r.getInitError())
                .nextInitTime(JooqPgSupport.toDate(r.getNextInitTime()))
                .createdBy(r.getCreatedBy())
                .updatedBy(r.getUpdatedBy())
                .createTime(JooqPgSupport.toDate(r.getCreateTime()))
                .updateTime(JooqPgSupport.toDate(r.getUpdateTime()))
                .deleted(r.getDeleted() == null ? null : r.getDeleted().intValue())
                .build();
    }
}
