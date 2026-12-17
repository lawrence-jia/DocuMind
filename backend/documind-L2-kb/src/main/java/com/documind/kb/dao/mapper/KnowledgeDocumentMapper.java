package com.documind.kb.dao.mapper;

import com.documind.foundation.database.IdGenerator;
import com.documind.foundation.database.JooqPgSupport;
import com.documind.foundation.database.PageResult;
import com.documind.jooq.tables.records.TKnowledgeDocumentRecord;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import lombok.RequiredArgsConstructor;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.documind.jooq.Tables.T_KNOWLEDGE_DOCUMENT;

@Repository
@RequiredArgsConstructor
public class KnowledgeDocumentMapper {

    private static final short NOT_DELETED = (short) 0;
    private static final short DELETED = (short) 1;

    private final DSLContext dsl;

    public KnowledgeDocumentDO selectById(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT)
                .where(T_KNOWLEDGE_DOCUMENT.ID.eq(id))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .fetchOne(this::toDO);
    }

    public KnowledgeDocumentDO selectByIdForUpdate(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT)
                .where(T_KNOWLEDGE_DOCUMENT.ID.eq(id))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .forUpdate()
                .fetchOne(this::toDO);
    }

    public List<KnowledgeDocumentDO> listByKbId(String kbId) {
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT)
                .where(T_KNOWLEDGE_DOCUMENT.KB_ID.eq(kbId))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .fetch(this::toDO);
    }

    public KnowledgeDocumentDO findByDataSourceAndLocation(String sourceId, String location) {
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT)
                .where(T_KNOWLEDGE_DOCUMENT.DATA_SOURCE_ID.eq(sourceId))
                .and(T_KNOWLEDGE_DOCUMENT.SOURCE_LOCATION.eq(location))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .fetchOne(this::toDO);
    }

    public List<KnowledgeDocumentDO> listForReconcileForUpdate(
            String sourceId, String kbId, boolean rolling, boolean withdrawn, java.util.Set<String> discovered) {
        Condition activeBranch = T_KNOWLEDGE_DOCUMENT.LIFECYCLE_STATUS.eq("active");
        if (rolling) {
            activeBranch = activeBranch.and(T_KNOWLEDGE_DOCUMENT.MISSING_SINCE.isNotNull());
        }
        Condition statusCond = activeBranch;
        if (!withdrawn && discovered != null && !discovered.isEmpty()) {
            statusCond = statusCond.or(
                    T_KNOWLEDGE_DOCUMENT.LIFECYCLE_STATUS.eq("archived")
                            .and(T_KNOWLEDGE_DOCUMENT.UPDATED_BY.eq("system"))
                            .and(T_KNOWLEDGE_DOCUMENT.MISSING_SINCE.isNotNull())
                            .and(T_KNOWLEDGE_DOCUMENT.SOURCE_LOCATION.in(discovered)));
        }
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT)
                .where(T_KNOWLEDGE_DOCUMENT.DATA_SOURCE_ID.eq(sourceId))
                .and(T_KNOWLEDGE_DOCUMENT.KB_ID.eq(kbId))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .and(statusCond)
                .orderBy(T_KNOWLEDGE_DOCUMENT.ID.asc())
                .forUpdate()
                .fetch(this::toDO);
    }

    public int updateReconcileState(String id, OffsetDateTime missingSince, java.util.Date updateTime,
                                    String lifecycleStatus, String updatedBy) {
        var step = dsl.update(T_KNOWLEDGE_DOCUMENT)
                .set(T_KNOWLEDGE_DOCUMENT.MISSING_SINCE, missingSince)
                .set(T_KNOWLEDGE_DOCUMENT.UPDATE_TIME, JooqPgSupport.toLocalDateTime(updateTime));
        if (lifecycleStatus != null) {
            step = step.set(T_KNOWLEDGE_DOCUMENT.LIFECYCLE_STATUS, lifecycleStatus);
        }
        if (updatedBy != null) {
            step = step.set(T_KNOWLEDGE_DOCUMENT.UPDATED_BY, updatedBy);
        }
        return step.where(T_KNOWLEDGE_DOCUMENT.ID.eq(id))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int updateEffectiveTo(String id, OffsetDateTime effectiveTo, String updatedBy, LocalDateTime updateTime) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT)
                .set(T_KNOWLEDGE_DOCUMENT.EFFECTIVE_TO, effectiveTo)
                .set(T_KNOWLEDGE_DOCUMENT.UPDATED_BY, updatedBy)
                .set(T_KNOWLEDGE_DOCUMENT.UPDATE_TIME, updateTime)
                .where(T_KNOWLEDGE_DOCUMENT.ID.eq(id))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int updateLifecycleStatus(String id, String lifecycleStatus, String updatedBy, LocalDateTime updateTime) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT)
                .set(T_KNOWLEDGE_DOCUMENT.LIFECYCLE_STATUS, lifecycleStatus)
                .set(T_KNOWLEDGE_DOCUMENT.UPDATED_BY, updatedBy)
                .set(T_KNOWLEDGE_DOCUMENT.UPDATE_TIME, updateTime)
                .where(T_KNOWLEDGE_DOCUMENT.ID.eq(id))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public List<KnowledgeDocumentDO> listByIdsForUpdate(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT)
                .where(T_KNOWLEDGE_DOCUMENT.ID.in(ids))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .orderBy(T_KNOWLEDGE_DOCUMENT.ID.asc())
                .forUpdate()
                .fetch(this::toDO);
    }

    public boolean existsActiveFileDuplicate(String kbId, String docName, String fileHash) {
        return dsl.fetchExists(
                dsl.selectOne()
                        .from(T_KNOWLEDGE_DOCUMENT)
                        .where(T_KNOWLEDGE_DOCUMENT.KB_ID.eq(kbId))
                        .and(T_KNOWLEDGE_DOCUMENT.SOURCE_TYPE.eq("file"))
                        .and(T_KNOWLEDGE_DOCUMENT.DOC_NAME.eq(docName))
                        .and(T_KNOWLEDGE_DOCUMENT.LIFECYCLE_STATUS.eq("active"))
                        .and(T_KNOWLEDGE_DOCUMENT.ENABLED.eq((short) 1))
                        .and(T_KNOWLEDGE_DOCUMENT.FILE_HASH.eq(fileHash))
                        .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED)));
    }

    public String findFirstActiveIdByHash(String kbId, String fileHash) {
        return dsl.select(T_KNOWLEDGE_DOCUMENT.ID)
                .from(T_KNOWLEDGE_DOCUMENT)
                .where(T_KNOWLEDGE_DOCUMENT.KB_ID.eq(kbId))
                .and(T_KNOWLEDGE_DOCUMENT.LIFECYCLE_STATUS.eq("active"))
                .and(T_KNOWLEDGE_DOCUMENT.ENABLED.eq((short) 1))
                .and(T_KNOWLEDGE_DOCUMENT.FILE_HASH.eq(fileHash))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .orderBy(T_KNOWLEDGE_DOCUMENT.ID.asc())
                .limit(1)
                .fetchOne(T_KNOWLEDGE_DOCUMENT.ID);
    }

    public List<KnowledgeDocumentDO> searchEnabledByName(String keyword, int limit) {
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT)
                .where(T_KNOWLEDGE_DOCUMENT.DOC_NAME.contains(keyword))
                .and(T_KNOWLEDGE_DOCUMENT.ENABLED.eq((short) 1))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .limit(limit)
                .fetch(this::toDO);
    }

    public int updateDocumentSettings(KnowledgeDocumentDO after, String updatedBy) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT)
                .set(T_KNOWLEDGE_DOCUMENT.DOC_NAME, after.getDocName())
                .set(T_KNOWLEDGE_DOCUMENT.PARSER_ENGINE, after.getParserEngine())
                .set(T_KNOWLEDGE_DOCUMENT.PARSER_CONFIG, JooqPgSupport.jsonb(after.getParserConfig()))
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_STRATEGY, after.getChunkStrategy())
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_CONFIG, JooqPgSupport.jsonb(after.getChunkConfig()))
                .set(T_KNOWLEDGE_DOCUMENT.SOURCE_TYPE, after.getSourceType())
                .set(T_KNOWLEDGE_DOCUMENT.SOURCE_LOCATION, after.getSourceLocation())
                .set(T_KNOWLEDGE_DOCUMENT.SCHEDULE_ENABLED, after.getScheduleEnabled() == null ? null : after.getScheduleEnabled().shortValue())
                .set(T_KNOWLEDGE_DOCUMENT.SCHEDULE_CRON, after.getScheduleCron())
                .set(T_KNOWLEDGE_DOCUMENT.UPDATED_BY, updatedBy)
                .set(T_KNOWLEDGE_DOCUMENT.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_DOCUMENT.ID.eq(after.getId()))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public long countRunningOrFinalizingInKb(String kbId) {
        Long count = dsl.selectCount()
                .from(T_KNOWLEDGE_DOCUMENT)
                .where(T_KNOWLEDGE_DOCUMENT.KB_ID.eq(kbId))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .and(T_KNOWLEDGE_DOCUMENT.STATUS.in("running", "finalizing"))
                .fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    public long countByKbId(String kbId) {
        Long count = dsl.selectCount()
                .from(T_KNOWLEDGE_DOCUMENT)
                .where(T_KNOWLEDGE_DOCUMENT.KB_ID.eq(kbId))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .fetchOne(0, Long.class);
        return count == null ? 0L : count;
    }

    public Map<String, Long> countByKbIds(List<String> kbIds) {
        Map<String, Long> result = new HashMap<>();
        if (kbIds == null || kbIds.isEmpty()) {
            return result;
        }
        var rows = dsl.select(T_KNOWLEDGE_DOCUMENT.KB_ID, DSL.count())
                .from(T_KNOWLEDGE_DOCUMENT)
                .where(T_KNOWLEDGE_DOCUMENT.KB_ID.in(kbIds))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .groupBy(T_KNOWLEDGE_DOCUMENT.KB_ID)
                .fetch();
        for (var row : rows) {
            String kbId = row.value1();
            Integer count = row.value2();
            if (kbId != null && count != null) {
                result.put(kbId, count.longValue());
            }
        }
        return result;
    }

    public PageResult<KnowledgeDocumentDO> findPage(
            String kbId, long current, long size, String status, String keyword) {
        List<Condition> conds = new ArrayList<>();
        conds.add(T_KNOWLEDGE_DOCUMENT.KB_ID.eq(kbId));
        conds.add(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED));
        if (status != null && !status.isBlank()) {
            conds.add(T_KNOWLEDGE_DOCUMENT.STATUS.eq(status));
        }
        if (keyword != null && !keyword.isBlank()) {
            conds.add(T_KNOWLEDGE_DOCUMENT.DOC_NAME.contains(keyword));
        }
        Condition where = DSL.and(conds);
        Long total = dsl.selectCount().from(T_KNOWLEDGE_DOCUMENT).where(where).fetchOne(0, Long.class);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return PageResult.empty(current, size);
        }
        long offset = (current - 1L) * size;
        List<KnowledgeDocumentDO> records = dsl.selectFrom(T_KNOWLEDGE_DOCUMENT)
                .where(where)
                .orderBy(T_KNOWLEDGE_DOCUMENT.UPDATE_TIME.desc(), T_KNOWLEDGE_DOCUMENT.ID.desc())
                .limit(size)
                .offset(offset)
                .fetch(this::toDO);
        return PageResult.of(records, totalCount, current, size);
    }

    public int insert(KnowledgeDocumentDO d) {
        if (d.getId() == null) {
            d.setId(IdGenerator.nextIdStr());
        }
        LocalDateTime now = LocalDateTime.now();
        if (d.getCreateTime() == null) {
            d.setCreateTime(JooqPgSupport.toDate(now));
        }
        if (d.getUpdateTime() == null) {
            d.setUpdateTime(JooqPgSupport.toDate(now));
        }
        if (d.getDeleted() == null) {
            d.setDeleted(0);
        }
        return dsl.insertInto(T_KNOWLEDGE_DOCUMENT)
                .set(T_KNOWLEDGE_DOCUMENT.ID, d.getId())
                .set(T_KNOWLEDGE_DOCUMENT.KB_ID, d.getKbId())
                .set(T_KNOWLEDGE_DOCUMENT.DOC_NAME, d.getDocName())
                .set(T_KNOWLEDGE_DOCUMENT.PARSER_ENGINE, d.getParserEngine())
                .set(T_KNOWLEDGE_DOCUMENT.PARSER_CONFIG, JooqPgSupport.jsonb(d.getParserConfig()))
                .set(T_KNOWLEDGE_DOCUMENT.SOURCE_TYPE, d.getSourceType())
                .set(T_KNOWLEDGE_DOCUMENT.SOURCE_LOCATION, d.getSourceLocation())
                .set(T_KNOWLEDGE_DOCUMENT.DATA_SOURCE_ID, d.getDataSourceId())
                .set(T_KNOWLEDGE_DOCUMENT.SCHEDULE_ENABLED, d.getScheduleEnabled() == null ? null : d.getScheduleEnabled().shortValue())
                .set(T_KNOWLEDGE_DOCUMENT.SCHEDULE_CRON, d.getScheduleCron())
                .set(T_KNOWLEDGE_DOCUMENT.ENABLED, d.getEnabled() == null ? null : d.getEnabled().shortValue())
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_COUNT, d.getChunkCount())
                .set(T_KNOWLEDGE_DOCUMENT.FILE_URL, d.getFileUrl())
                .set(T_KNOWLEDGE_DOCUMENT.FILE_TYPE, d.getFileType())
                .set(T_KNOWLEDGE_DOCUMENT.FILE_SIZE, d.getFileSize())
                .set(T_KNOWLEDGE_DOCUMENT.FILE_HASH, d.getFileHash())
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_STRATEGY, d.getChunkStrategy())
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_CONFIG, JooqPgSupport.jsonb(d.getChunkConfig()))
                .set(T_KNOWLEDGE_DOCUMENT.STATUS, d.getStatus())
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_TASK_ID, d.getChunkTaskId())
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_VERSION,
                        JooqPgSupport.insertValueOrDefault(T_KNOWLEDGE_DOCUMENT.CHUNK_VERSION, d.getChunkVersion()))
                .set(T_KNOWLEDGE_DOCUMENT.PUBLISHED_PARSE_VERSION,
                        JooqPgSupport.insertValueOrDefault(T_KNOWLEDGE_DOCUMENT.PUBLISHED_PARSE_VERSION, d.getPublishedParseVersion()))
                .set(T_KNOWLEDGE_DOCUMENT.PARSE_FINGERPRINT, d.getParseFingerprint())
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_FINGERPRINT, d.getChunkFingerprint())
                .set(T_KNOWLEDGE_DOCUMENT.INDEX_FINGERPRINT, d.getIndexFingerprint())
                .set(T_KNOWLEDGE_DOCUMENT.PUBLISHED_CONFIG, JooqPgSupport.jsonb(d.getPublishedConfig()))
                .set(T_KNOWLEDGE_DOCUMENT.MISSING_SINCE, d.getMissingSince())
                .set(T_KNOWLEDGE_DOCUMENT.DOC_FAMILY_ID, d.getDocFamilyId())
                .set(T_KNOWLEDGE_DOCUMENT.VERSION_LABEL, d.getVersionLabel())
                .set(T_KNOWLEDGE_DOCUMENT.SUPERSEDES_DOC_ID, d.getSupersedesDocId())
                .set(T_KNOWLEDGE_DOCUMENT.LIFECYCLE_STATUS, d.getLifecycleStatus())
                .set(T_KNOWLEDGE_DOCUMENT.EFFECTIVE_FROM, d.getEffectiveFrom())
                .set(T_KNOWLEDGE_DOCUMENT.EFFECTIVE_TO, d.getEffectiveTo())
                .set(T_KNOWLEDGE_DOCUMENT.AUTHORITY_TIER, d.getAuthorityTier() == null ? null : d.getAuthorityTier().shortValue())
                .set(T_KNOWLEDGE_DOCUMENT.CREATED_BY, d.getCreatedBy())
                .set(T_KNOWLEDGE_DOCUMENT.UPDATED_BY, d.getUpdatedBy())
                .set(T_KNOWLEDGE_DOCUMENT.CREATE_TIME, JooqPgSupport.toLocalDateTime(d.getCreateTime()))
                .set(T_KNOWLEDGE_DOCUMENT.UPDATE_TIME, JooqPgSupport.toLocalDateTime(d.getUpdateTime()))
                .set(T_KNOWLEDGE_DOCUMENT.DELETED, d.getDeleted().shortValue())
                .set(T_KNOWLEDGE_DOCUMENT.CHUNKING_DIAGNOSTICS, JooqPgSupport.jsonb(d.getChunkingDiagnostics()))
                .set(T_KNOWLEDGE_DOCUMENT.PROCESSING_STAGE, d.getProcessingStage())
                .set(T_KNOWLEDGE_DOCUMENT.PENDING_SUBTASKS_COUNT,
                        JooqPgSupport.insertValueOrDefault(T_KNOWLEDGE_DOCUMENT.PENDING_SUBTASKS_COUNT, d.getPendingSubtasksCount()))
                .set(T_KNOWLEDGE_DOCUMENT.SUMMARY, d.getSummary())
                .set(T_KNOWLEDGE_DOCUMENT.PROCESSING_ERRORS,
                        JooqPgSupport.insertValueOrDefault(T_KNOWLEDGE_DOCUMENT.PROCESSING_ERRORS, JooqPgSupport.jsonb(d.getProcessingErrors())))
                .set(T_KNOWLEDGE_DOCUMENT.SUMMARY_PROFILE, JooqPgSupport.jsonb(d.getSummaryProfile()))
                .set(T_KNOWLEDGE_DOCUMENT.PROCESSING_CONFIG, JooqPgSupport.jsonb(d.getProcessingConfig()))
                .execute();
    }

    public int updateById(KnowledgeDocumentDO d) {
        LocalDateTime updateTime = d.getUpdateTime() != null
                ? JooqPgSupport.toLocalDateTime(d.getUpdateTime())
                : LocalDateTime.now();
        return dsl.update(T_KNOWLEDGE_DOCUMENT)
                .set(T_KNOWLEDGE_DOCUMENT.DOC_NAME, d.getDocName())
                .set(T_KNOWLEDGE_DOCUMENT.PARSER_ENGINE, d.getParserEngine())
                .set(T_KNOWLEDGE_DOCUMENT.PARSER_CONFIG, JooqPgSupport.jsonb(d.getParserConfig()))
                .set(T_KNOWLEDGE_DOCUMENT.SOURCE_TYPE, d.getSourceType())
                .set(T_KNOWLEDGE_DOCUMENT.SOURCE_LOCATION, d.getSourceLocation())
                .set(T_KNOWLEDGE_DOCUMENT.DATA_SOURCE_ID, d.getDataSourceId())
                .set(T_KNOWLEDGE_DOCUMENT.SCHEDULE_ENABLED, d.getScheduleEnabled() == null ? null : d.getScheduleEnabled().shortValue())
                .set(T_KNOWLEDGE_DOCUMENT.SCHEDULE_CRON, d.getScheduleCron())
                .set(T_KNOWLEDGE_DOCUMENT.ENABLED, d.getEnabled() == null ? null : d.getEnabled().shortValue())
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_COUNT, d.getChunkCount())
                .set(T_KNOWLEDGE_DOCUMENT.FILE_URL, d.getFileUrl())
                .set(T_KNOWLEDGE_DOCUMENT.FILE_TYPE, d.getFileType())
                .set(T_KNOWLEDGE_DOCUMENT.FILE_SIZE, d.getFileSize())
                .set(T_KNOWLEDGE_DOCUMENT.FILE_HASH, d.getFileHash())
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_STRATEGY, d.getChunkStrategy())
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_CONFIG, JooqPgSupport.jsonb(d.getChunkConfig()))
                .set(T_KNOWLEDGE_DOCUMENT.STATUS, d.getStatus())
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_TASK_ID, d.getChunkTaskId())
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_VERSION, d.getChunkVersion())
                .set(T_KNOWLEDGE_DOCUMENT.PUBLISHED_PARSE_VERSION, d.getPublishedParseVersion())
                .set(T_KNOWLEDGE_DOCUMENT.PARSE_FINGERPRINT, d.getParseFingerprint())
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_FINGERPRINT, d.getChunkFingerprint())
                .set(T_KNOWLEDGE_DOCUMENT.INDEX_FINGERPRINT, d.getIndexFingerprint())
                .set(T_KNOWLEDGE_DOCUMENT.PUBLISHED_CONFIG, JooqPgSupport.jsonb(d.getPublishedConfig()))
                .set(T_KNOWLEDGE_DOCUMENT.MISSING_SINCE, d.getMissingSince())
                .set(T_KNOWLEDGE_DOCUMENT.DOC_FAMILY_ID, d.getDocFamilyId())
                .set(T_KNOWLEDGE_DOCUMENT.VERSION_LABEL, d.getVersionLabel())
                .set(T_KNOWLEDGE_DOCUMENT.SUPERSEDES_DOC_ID, d.getSupersedesDocId())
                .set(T_KNOWLEDGE_DOCUMENT.LIFECYCLE_STATUS, d.getLifecycleStatus())
                .set(T_KNOWLEDGE_DOCUMENT.EFFECTIVE_FROM, d.getEffectiveFrom())
                .set(T_KNOWLEDGE_DOCUMENT.EFFECTIVE_TO, d.getEffectiveTo())
                .set(T_KNOWLEDGE_DOCUMENT.AUTHORITY_TIER, d.getAuthorityTier() == null ? null : d.getAuthorityTier().shortValue())
                .set(T_KNOWLEDGE_DOCUMENT.UPDATED_BY, d.getUpdatedBy())
                .set(T_KNOWLEDGE_DOCUMENT.UPDATE_TIME, updateTime)
                .set(T_KNOWLEDGE_DOCUMENT.CHUNKING_DIAGNOSTICS, JooqPgSupport.jsonb(d.getChunkingDiagnostics()))
                .set(T_KNOWLEDGE_DOCUMENT.PROCESSING_STAGE, d.getProcessingStage())
                .set(T_KNOWLEDGE_DOCUMENT.PENDING_SUBTASKS_COUNT, d.getPendingSubtasksCount())
                .set(T_KNOWLEDGE_DOCUMENT.SUMMARY, d.getSummary())
                .set(T_KNOWLEDGE_DOCUMENT.PROCESSING_ERRORS, JooqPgSupport.jsonb(d.getProcessingErrors()))
                .set(T_KNOWLEDGE_DOCUMENT.SUMMARY_PROFILE, JooqPgSupport.jsonb(d.getSummaryProfile()))
                .set(T_KNOWLEDGE_DOCUMENT.PROCESSING_CONFIG, JooqPgSupport.jsonb(d.getProcessingConfig()))
                .where(T_KNOWLEDGE_DOCUMENT.ID.eq(d.getId()))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int updateChunkCount(String docId, int count) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT)
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_COUNT, count)
                .where(T_KNOWLEDGE_DOCUMENT.ID.eq(docId))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int incrementChunkCount(String docId) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT)
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_COUNT, DSL.coalesce(T_KNOWLEDGE_DOCUMENT.CHUNK_COUNT, 0).plus(1))
                .where(T_KNOWLEDGE_DOCUMENT.ID.eq(docId))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int decrementChunkCount(String docId) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT)
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_COUNT,
                        DSL.when(T_KNOWLEDGE_DOCUMENT.CHUNK_COUNT.gt(0), T_KNOWLEDGE_DOCUMENT.CHUNK_COUNT.minus(1))
                                .otherwise(0))
                .where(T_KNOWLEDGE_DOCUMENT.ID.eq(docId))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int updateEnabled(String docId, int enabled, String updatedBy) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT)
                .set(T_KNOWLEDGE_DOCUMENT.ENABLED, (short) enabled)
                .set(T_KNOWLEDGE_DOCUMENT.UPDATED_BY, updatedBy)
                .set(T_KNOWLEDGE_DOCUMENT.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_DOCUMENT.ID.eq(docId))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int acceptChunkTask(String docId, String taskId, long taskVersion, String updatedBy, java.util.Date now) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT)
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_TASK_ID, taskId)
                .set(T_KNOWLEDGE_DOCUMENT.CHUNK_VERSION, taskVersion)
                .set(T_KNOWLEDGE_DOCUMENT.STATUS, "running")
                .set(T_KNOWLEDGE_DOCUMENT.PROCESSING_STAGE, "queued")
                .set(T_KNOWLEDGE_DOCUMENT.PENDING_SUBTASKS_COUNT, 0)
                .set(T_KNOWLEDGE_DOCUMENT.UPDATED_BY, updatedBy)
                .set(T_KNOWLEDGE_DOCUMENT.UPDATE_TIME, JooqPgSupport.toLocalDateTime(now))
                .where(T_KNOWLEDGE_DOCUMENT.ID.eq(docId))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int markChunkTaskStopped(String docId, String state, java.util.Date endTime) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT)
                .set(T_KNOWLEDGE_DOCUMENT.STATUS, state)
                .set(T_KNOWLEDGE_DOCUMENT.PENDING_SUBTASKS_COUNT, 0)
                .set(T_KNOWLEDGE_DOCUMENT.PROCESSING_STAGE, state)
                .set(T_KNOWLEDGE_DOCUMENT.UPDATE_TIME, JooqPgSupport.toLocalDateTime(endTime))
                .where(T_KNOWLEDGE_DOCUMENT.ID.eq(docId))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int softDeleteById(String docId, String updatedBy) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT)
                .set(T_KNOWLEDGE_DOCUMENT.DELETED, DELETED)
                .set(T_KNOWLEDGE_DOCUMENT.UPDATED_BY, updatedBy)
                .set(T_KNOWLEDGE_DOCUMENT.UPDATE_TIME, LocalDateTime.now())
                .where(T_KNOWLEDGE_DOCUMENT.ID.eq(docId))
                .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public KnowledgeDocumentDO toDO(TKnowledgeDocumentRecord r) {
        return KnowledgeDocumentDO.builder()
                .id(r.getId())
                .kbId(r.getKbId())
                .docName(r.getDocName())
                .parserEngine(r.getParserEngine())
                .parserConfig(JooqPgSupport.jsonbString(r.getParserConfig()))
                .sourceType(r.getSourceType())
                .sourceLocation(r.getSourceLocation())
                .dataSourceId(r.getDataSourceId())
                .scheduleEnabled(r.getScheduleEnabled() == null ? null : r.getScheduleEnabled().intValue())
                .scheduleCron(r.getScheduleCron())
                .enabled(r.getEnabled() == null ? null : r.getEnabled().intValue())
                .chunkCount(r.getChunkCount())
                .fileUrl(r.getFileUrl())
                .fileType(r.getFileType())
                .fileSize(r.getFileSize())
                .fileHash(r.getFileHash())
                .chunkStrategy(r.getChunkStrategy())
                .chunkConfig(JooqPgSupport.jsonbString(r.getChunkConfig()))
                .status(r.getStatus())
                .chunkTaskId(r.getChunkTaskId())
                .chunkVersion(r.getChunkVersion())
                .publishedParseVersion(r.getPublishedParseVersion())
                .parseFingerprint(r.getParseFingerprint())
                .chunkFingerprint(r.getChunkFingerprint())
                .indexFingerprint(r.getIndexFingerprint())
                .publishedConfig(JooqPgSupport.jsonbString(r.getPublishedConfig()))
                .missingSince(r.getMissingSince())
                .docFamilyId(r.getDocFamilyId())
                .versionLabel(r.getVersionLabel())
                .supersedesDocId(r.getSupersedesDocId())
                .lifecycleStatus(r.getLifecycleStatus())
                .effectiveFrom(r.getEffectiveFrom())
                .effectiveTo(r.getEffectiveTo())
                .authorityTier(r.getAuthorityTier() == null ? null : r.getAuthorityTier().intValue())
                .createdBy(r.getCreatedBy())
                .updatedBy(r.getUpdatedBy())
                .createTime(JooqPgSupport.toDate(r.getCreateTime()))
                .updateTime(JooqPgSupport.toDate(r.getUpdateTime()))
                .deleted(r.getDeleted() == null ? null : r.getDeleted().intValue())
                .chunkingDiagnostics(JooqPgSupport.jsonbString(r.getChunkingDiagnostics()))
                .processingStage(r.getProcessingStage())
                .pendingSubtasksCount(r.getPendingSubtasksCount())
                .summary(r.getSummary())
                .processingErrors(JooqPgSupport.jsonbString(r.getProcessingErrors()))
                .summaryProfile(JooqPgSupport.jsonbString(r.getSummaryProfile()))
                .processingConfig(JooqPgSupport.jsonbString(r.getProcessingConfig()))
                .build();
    }
}
