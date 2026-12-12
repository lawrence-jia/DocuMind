package com.documind.kb.dao.mapper;

import com.documind.foundation.database.IdGenerator;
import com.documind.foundation.database.JooqPgSupport;
import com.documind.foundation.database.PageResult;
import com.documind.jooq.tables.records.TKnowledgeDocumentChunkLogRecord;
import com.documind.kb.dao.entity.KnowledgeDocumentChunkLogDO;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;

import static com.documind.jooq.Tables.T_KNOWLEDGE_DOCUMENT_CHUNK_LOG;

/**
 * 知识库文档分块日志 Mapper（jOOQ 实现）
 */
@Repository
@RequiredArgsConstructor
public class KnowledgeDocumentChunkLogMapper {

    private final DSLContext dsl;

    public KnowledgeDocumentChunkLogDO selectById(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG)
                .where(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.ID.eq(id))
                .fetchOne(this::toDO);
    }

    public int insert(KnowledgeDocumentChunkLogDO log) {
        if (log.getId() == null) {
            log.setId(IdGenerator.nextIdStr());
        }
        LocalDateTime now = LocalDateTime.now();
        if (log.getCreateTime() == null) {
            log.setCreateTime(JooqPgSupport.toDate(now));
        }
        if (log.getUpdateTime() == null) {
            log.setUpdateTime(JooqPgSupport.toDate(now));
        }
        return dsl.insertInto(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG)
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.ID, log.getId())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.DOC_ID, log.getDocId())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.TASK_VERSION, log.getTaskVersion())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.DEADLINE, JooqPgSupport.toLocalDateTime(log.getDeadline()))
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.SCHEDULE_ID, log.getScheduleId())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.SCHEDULE_TOKEN, log.getScheduleToken())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.SOURCE_PUBLISHED, log.getSourcePublished() != null ? log.getSourcePublished() : Boolean.FALSE)
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.STATUS, log.getStatus())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.STAGE, log.getStage())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.REPROCESS_STAGE, log.getReprocessStage())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.CHUNK_STRATEGY, log.getChunkStrategy())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.EXTRACT_DURATION, log.getExtractDuration())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.CHUNK_DURATION, log.getChunkDuration())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.EMBED_DURATION, log.getEmbedDuration())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.PERSIST_DURATION, log.getPersistDuration())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.TOTAL_DURATION, log.getTotalDuration())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.CHUNK_COUNT, log.getChunkCount())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.ERROR_MESSAGE, log.getErrorMessage())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.START_TIME, JooqPgSupport.toLocalDateTime(log.getStartTime()))
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.END_TIME, JooqPgSupport.toLocalDateTime(log.getEndTime()))
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.CREATE_TIME, JooqPgSupport.toLocalDateTime(log.getCreateTime()))
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.UPDATE_TIME, JooqPgSupport.toLocalDateTime(log.getUpdateTime()))
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.CHUNKING_DIAGNOSTICS, JooqPgSupport.jsonb(log.getChunkingDiagnostics()))
                .execute();
    }

    public int updateById(KnowledgeDocumentChunkLogDO log) {
        LocalDateTime updateTime = log.getUpdateTime() != null
                ? JooqPgSupport.toLocalDateTime(log.getUpdateTime())
                : LocalDateTime.now();
        return dsl.update(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG)
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.STATUS, log.getStatus())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.STAGE, log.getStage())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.REPROCESS_STAGE, log.getReprocessStage())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.SOURCE_PUBLISHED, log.getSourcePublished() != null ? log.getSourcePublished() : Boolean.FALSE)
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.EXTRACT_DURATION, log.getExtractDuration())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.CHUNK_DURATION, log.getChunkDuration())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.EMBED_DURATION, log.getEmbedDuration())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.PERSIST_DURATION, log.getPersistDuration())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.TOTAL_DURATION, log.getTotalDuration())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.CHUNK_COUNT, log.getChunkCount())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.ERROR_MESSAGE, log.getErrorMessage())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.START_TIME, JooqPgSupport.toLocalDateTime(log.getStartTime()))
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.END_TIME, JooqPgSupport.toLocalDateTime(log.getEndTime()))
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.DEADLINE, JooqPgSupport.toLocalDateTime(log.getDeadline()))
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.UPDATE_TIME, updateTime)
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.CHUNKING_DIAGNOSTICS, JooqPgSupport.jsonb(log.getChunkingDiagnostics()))
                .where(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.ID.eq(log.getId()))
                .execute();
    }

    public int updateProgress(KnowledgeDocumentChunkLogDO progress) {
        var step = dsl.update(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG)
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.STAGE, progress.getStage())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.CHUNK_COUNT, progress.getChunkCount())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.EXTRACT_DURATION, progress.getExtractDuration())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.CHUNK_DURATION, progress.getChunkDuration())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.EMBED_DURATION, progress.getEmbedDuration())
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.PERSIST_DURATION, progress.getPersistDuration());
        if (progress.getChunkingDiagnostics() != null) {
            step = step.set(
                    T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.CHUNKING_DIAGNOSTICS,
                    JooqPgSupport.jsonb(progress.getChunkingDiagnostics()));
        }
        return step.where(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.ID.eq(progress.getId())).execute();
    }

    public int markSourcePublished(String id) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG)
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.SOURCE_PUBLISHED, true)
                .where(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.ID.eq(id))
                .execute();
    }

    public int markStopped(String id, String status, String errorMessage, Date endTime, long totalDuration) {
        return dsl.update(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG)
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.STATUS, status)
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.ERROR_MESSAGE, errorMessage)
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.END_TIME, JooqPgSupport.toLocalDateTime(endTime))
                .set(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.TOTAL_DURATION, totalDuration)
                .where(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.ID.eq(id))
                .execute();
    }

    public List<KnowledgeDocumentChunkLogDO> listExpiredActive(Date now, int limit) {
        LocalDateTime ldt = JooqPgSupport.toLocalDateTime(now);
        return dsl.selectFrom(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG)
                .where(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.STATUS.in("pending", "running"))
                .and(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.DEADLINE.isNotNull())
                .and(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.DEADLINE.lt(ldt))
                .orderBy(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.DEADLINE.asc(), T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.ID.asc())
                .limit(limit)
                .fetch(this::toDO);
    }

    public PageResult<KnowledgeDocumentChunkLogDO> findPageByDocId(String docId, long current, long size) {
        var cond = T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.DOC_ID.eq(docId);
        Long total = dsl.selectCount().from(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG).where(cond).fetchOne(0, Long.class);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return PageResult.empty(current, size);
        }
        long offset = (current - 1L) * size;
        List<KnowledgeDocumentChunkLogDO> records = dsl.selectFrom(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG)
                .where(cond)
                .orderBy(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.CREATE_TIME.desc(), T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.ID.desc())
                .limit(size)
                .offset(offset)
                .fetch(this::toDO);
        return PageResult.of(records, totalCount, current, size);
    }

    public int deleteExpired(Date cutoff) {
        return dsl.deleteFrom(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG)
                .where(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.STATUS.in("success", "failed"))
                .and(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.END_TIME.lt(JooqPgSupport.toLocalDateTime(cutoff)))
                .execute();
    }

    private KnowledgeDocumentChunkLogDO toDO(TKnowledgeDocumentChunkLogRecord r) {
        return KnowledgeDocumentChunkLogDO.builder()
                .id(r.getId())
                .docId(r.getDocId())
                .taskVersion(r.getTaskVersion())
                .deadline(JooqPgSupport.toDate(r.getDeadline()))
                .scheduleId(r.getScheduleId())
                .scheduleToken(r.getScheduleToken())
                .sourcePublished(r.getSourcePublished())
                .status(r.getStatus())
                .stage(r.getStage())
                .reprocessStage(r.getReprocessStage())
                .chunkStrategy(r.getChunkStrategy())
                .extractDuration(r.getExtractDuration())
                .chunkDuration(r.getChunkDuration())
                .embedDuration(r.getEmbedDuration())
                .persistDuration(r.getPersistDuration())
                .totalDuration(r.getTotalDuration())
                .chunkCount(r.getChunkCount())
                .errorMessage(r.getErrorMessage())
                .startTime(JooqPgSupport.toDate(r.getStartTime()))
                .endTime(JooqPgSupport.toDate(r.getEndTime()))
                .createTime(JooqPgSupport.toDate(r.getCreateTime()))
                .updateTime(JooqPgSupport.toDate(r.getUpdateTime()))
                .chunkingDiagnostics(JooqPgSupport.jsonbString(r.getChunkingDiagnostics()))
                .build();
    }
}
