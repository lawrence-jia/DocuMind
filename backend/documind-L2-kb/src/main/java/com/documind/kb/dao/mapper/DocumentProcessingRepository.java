package com.documind.kb.dao.mapper;

import com.documind.foundation.database.PageResult;
import com.documind.kb.controller.DocumentProcessingController.ProcessingTask;
import com.documind.kb.schedule.KnowledgeLogSanitizer;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

import static com.documind.jooq.Tables.T_DOCUMENT_IMAGE_TASK;
import static com.documind.jooq.Tables.T_DOCUMENT_TAG;
import static com.documind.jooq.Tables.T_INDEX_STORAGE_SCOPE;
import static com.documind.jooq.Tables.T_KNOWLEDGE_DOCUMENT_CHUNK_LOG;
import static com.documind.jooq.Tables.T_KNOWLEDGE_TAG;

@Repository
@RequiredArgsConstructor
public class DocumentProcessingRepository {

    private static final String PROCESSING_TASKS = """
            WITH tasks AS (
                SELECT id, kind, status, attempts, error_message, create_time
                FROM t_document_enrichment_task WHERE doc_id=? AND parse_version=?
                UNION ALL
                SELECT id, 'image', status, attempts, error_message, create_time
                FROM t_document_image_task WHERE doc_id=? AND parse_version=?
            )
            """;

    private final DSLContext dsl;

    public Map<String, Object> findChunkLogSummary(String chunkTaskId, String docId) {
        if (chunkTaskId == null) {
            return Map.of();
        }
        var record = dsl.select(
                        T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.TASK_VERSION,
                        T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.STATUS,
                        T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.ERROR_MESSAGE)
                .from(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG)
                .where(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.ID.eq(chunkTaskId))
                .and(T_KNOWLEDGE_DOCUMENT_CHUNK_LOG.DOC_ID.eq(docId))
                .fetchOne();
        return record == null ? Map.of() : record.intoMap();
    }

    public List<Map<String, Object>> countImageStatuses(String docId, long version) {
        return dsl.resultQuery(
                        """
                        SELECT status, count(*) AS count
                        FROM t_document_image_task WHERE doc_id=? AND parse_version=? GROUP BY status
                        """,
                        docId, version)
                .fetchMaps();
    }

    public List<String> findImageErrors(String docId, long version) {
        return dsl.selectDistinct(T_DOCUMENT_IMAGE_TASK.ERROR_MESSAGE)
                .from(T_DOCUMENT_IMAGE_TASK)
                .where(T_DOCUMENT_IMAGE_TASK.DOC_ID.eq(docId))
                .and(T_DOCUMENT_IMAGE_TASK.PARSE_VERSION.eq(version))
                .and(T_DOCUMENT_IMAGE_TASK.STATUS.eq("failed"))
                .and(T_DOCUMENT_IMAGE_TASK.ERROR_MESSAGE.isNotNull())
                .orderBy(T_DOCUMENT_IMAGE_TASK.ERROR_MESSAGE)
                .limit(5)
                .fetch(T_DOCUMENT_IMAGE_TASK.ERROR_MESSAGE);
    }

    public int countImageWarnings(String docId, long version) {
        Integer count = dsl.resultQuery(
                        """
                        SELECT count(*) FROM t_document_image_task WHERE doc_id=? AND parse_version=?
                          AND status='success'
                          AND (result_json->>'caption_status'='unconfigured'
                               OR CASE WHEN jsonb_typeof(result_json->'errors')='array'
                                       THEN jsonb_array_length(result_json->'errors')>0 ELSE FALSE END)
                        """,
                        docId, version)
                .fetchOne(0, Integer.class);
        return count == null ? 0 : count;
    }

    public List<Map<String, Object>> findDocumentTags(String docId, Long parseVersion) {
        if (parseVersion == null) {
            return List.of();
        }
        var dt = T_DOCUMENT_TAG.as("dt");
        var t = T_KNOWLEDGE_TAG.as("t");
        return dsl.select(t.ID, t.NAME)
                .from(dt)
                .join(t).on(t.ID.eq(dt.TAG_ID))
                .where(dt.DOC_ID.eq(docId))
                .and(dt.PARSE_VERSION.eq(parseVersion))
                .fetchMaps();
    }

    public PageResult<ProcessingTask> findProcessingTasks(String docId, long version, long current, long size) {
        long page = Math.max(1L, current);
        long pageSize = Math.max(1L, Math.min(size, 100L));
        Long total = dsl.resultQuery(PROCESSING_TASKS + "SELECT count(*) FROM tasks", docId, version, docId, version)
                .fetchOne(0, Long.class);
        long totalCount = total == null ? 0L : total;
        if (totalCount == 0L) {
            return PageResult.empty(page, pageSize);
        }
        long offset = (page - 1L) * pageSize;
        List<ProcessingTask> records = dsl.resultQuery(
                        PROCESSING_TASKS + """
                                SELECT id, kind, status, attempts, error_message FROM tasks
                                ORDER BY create_time DESC, id DESC, kind
                                LIMIT ? OFFSET ?
                                """,
                        docId, version, docId, version, pageSize, offset)
                .fetch(r -> new ProcessingTask(
                        r.get("id", String.class),
                        r.get("kind", String.class),
                        r.get("status", String.class),
                        r.get("attempts", Integer.class),
                        KnowledgeLogSanitizer.sanitize(r.get("error_message", String.class))));
        return PageResult.of(records, totalCount, page, pageSize);
    }

    public void lockDefaultStorageScope() {
        dsl.select(T_INDEX_STORAGE_SCOPE.QUOTA_BYTES)
                .from(T_INDEX_STORAGE_SCOPE)
                .where(T_INDEX_STORAGE_SCOPE.ID.eq("default"))
                .forUpdate()
                .fetchOne();
    }

    public long sumDefaultUsedBytes() {
        Long used = dsl.resultQuery(
                        "SELECT COALESCE(sum(bytes),0) FROM t_document_index_allocation WHERE scope_id='default'")
                .fetchOne(0, Long.class);
        return used == null ? 0L : used;
    }

    public void updateDefaultQuota(long quotaBytes) {
        dsl.update(T_INDEX_STORAGE_SCOPE)
                .set(T_INDEX_STORAGE_SCOPE.QUOTA_BYTES, quotaBytes)
                .where(T_INDEX_STORAGE_SCOPE.ID.eq("default"))
                .execute();
    }
}
