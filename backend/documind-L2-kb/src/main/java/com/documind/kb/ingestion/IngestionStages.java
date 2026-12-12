package com.documind.kb.ingestion;

import com.documind.kb.dao.entity.KnowledgeDocumentChunkLogDO;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.documind.jooq.Tables.T_DOCUMENT_INDEX_ALLOCATION;
import static com.documind.jooq.Tables.T_DOCUMENT_PROCESSING_STAGE;
import static com.documind.jooq.Tables.T_KNOWLEDGE_CHUNK;
import static com.documind.jooq.Tables.T_KNOWLEDGE_DOCUMENT;
import static com.documind.jooq.Tables.T_KNOWLEDGE_VECTOR;

@Service
@RequiredArgsConstructor
public class IngestionStages {
    private final DSLContext dsl;
    private final ObjectMapper json;

    public String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public void record(
            KnowledgeDocumentChunkLogDO task,
            String stage,
            String state,
            Object details,
            String error) {
        dsl.execute(
                """
                WITH current_task AS (
                    SELECT id FROM t_knowledge_document
                    WHERE id=? AND chunk_version=? AND chunk_task_id=? AND deleted=0
                      AND (status IN ('running','finalizing') OR (status='completed' AND ?='done'))
                    FOR UPDATE
                )
                INSERT INTO t_document_processing_stage
                    (doc_id,parse_version,stage,status,details,error_message,finished_at)
                SELECT id,?,?,?,?::jsonb,?,CASE WHEN ?='running' THEN NULL ELSE CURRENT_TIMESTAMP END
                FROM current_task
                ON CONFLICT(doc_id,parse_version,stage) DO UPDATE
                    SET status=EXCLUDED.status,details=EXCLUDED.details,
                        error_message=EXCLUDED.error_message,finished_at=EXCLUDED.finished_at
                """,
                task.getDocId(),
                task.getTaskVersion(),
                task.getId(),
                state,
                task.getTaskVersion(),
                stage,
                state,
                encode(details),
                com.documind.kb.schedule.KnowledgeLogSanitizer.sanitize(error, 512),
                state);
        if ("running".equals(state)) {
            dsl.update(T_KNOWLEDGE_DOCUMENT)
                    .set(T_KNOWLEDGE_DOCUMENT.PROCESSING_STAGE, stage)
                    .where(T_KNOWLEDGE_DOCUMENT.ID.eq(task.getDocId()))
                    .and(T_KNOWLEDGE_DOCUMENT.CHUNK_VERSION.eq(task.getTaskVersion()))
                    .and(T_KNOWLEDGE_DOCUMENT.CHUNK_TASK_ID.eq(task.getId()))
                    .and(T_KNOWLEDGE_DOCUMENT.DELETED.eq((short) 0))
                    .and(T_KNOWLEDGE_DOCUMENT.STATUS.in("running", "finalizing"))
                    .execute();
        }
    }

    /** Terminate unfinished work for one attempt while the caller holds its document lock. */
    public void stopAttempt(KnowledgeDocumentChunkLogDO task, String state, String reason) {
        String doc = task.getDocId();
        long version = task.getTaskVersion();
        dsl.execute(
                """
                UPDATE t_document_processing_stage
                SET status=?, error_message=?, finished_at=CURRENT_TIMESTAMP
                WHERE doc_id=? AND parse_version=? AND status='running'
                """,
                state,
                com.documind.kb.schedule.KnowledgeLogSanitizer.sanitize(reason, 512),
                doc,
                version);
        for (String table : List.of(
                "t_document_image_task",
                "t_document_postprocess",
                "t_document_enrichment_task")) {
            dsl.execute(
                    "UPDATE " + table
                            + " SET status='cancelled',lease_token=NULL,lease_until=NULL"
                            + " WHERE doc_id=? AND parse_version=? AND status IN ('pending','running')",
                    doc,
                    version);
        }
        dsl.execute(
                """
                UPDATE t_wiki_ingest_op SET status='cancelled'
                WHERE doc_id=? AND parse_version=? AND status IN ('pending','running')
                """,
                doc,
                version);
        discardUnpublished(doc, version);
    }

    /** Serialize cleanup with publication and recheck any selection made by the recovery sweep. */
    public void discardCandidate(String doc, long version, boolean onlyInactive) {
        var current = dsl.select(
                        T_KNOWLEDGE_DOCUMENT.PUBLISHED_PARSE_VERSION,
                        T_KNOWLEDGE_DOCUMENT.CHUNK_VERSION,
                        T_KNOWLEDGE_DOCUMENT.STATUS,
                        T_KNOWLEDGE_DOCUMENT.ENABLED,
                        T_KNOWLEDGE_DOCUMENT.DELETED)
                .from(T_KNOWLEDGE_DOCUMENT)
                .where(T_KNOWLEDGE_DOCUMENT.ID.eq(doc))
                .forUpdate()
                .fetchOne();
        if (current != null) {
            if (Objects.equals(current.get(T_KNOWLEDGE_DOCUMENT.PUBLISHED_PARSE_VERSION), version)) return;
            if (onlyInactive
                    && Objects.equals(current.get(T_KNOWLEDGE_DOCUMENT.CHUNK_VERSION), version)
                    && Short.valueOf((short) 0).equals(current.get(T_KNOWLEDGE_DOCUMENT.DELETED))
                    && Short.valueOf((short) 1).equals(current.get(T_KNOWLEDGE_DOCUMENT.ENABLED))
                    && ("running".equals(current.get(T_KNOWLEDGE_DOCUMENT.STATUS))
                            || "finalizing".equals(current.get(T_KNOWLEDGE_DOCUMENT.STATUS))))
                return;
        }
        discardUnpublished(doc, version);
    }

    private void discardUnpublished(String doc, long version) {
        dsl.deleteFrom(T_KNOWLEDGE_VECTOR)
                .where(T_KNOWLEDGE_VECTOR.ID.in(
                        dsl.select(T_KNOWLEDGE_CHUNK.ID)
                                .from(T_KNOWLEDGE_CHUNK)
                                .where(T_KNOWLEDGE_CHUNK.DOC_ID.eq(doc))
                                .and(T_KNOWLEDGE_CHUNK.PARSE_VERSION.eq(version))
                                .and(T_KNOWLEDGE_CHUNK.PUBLISHED.isFalse())))
                .execute();
        dsl.deleteFrom(T_KNOWLEDGE_CHUNK)
                .where(T_KNOWLEDGE_CHUNK.DOC_ID.eq(doc))
                .and(T_KNOWLEDGE_CHUNK.PARSE_VERSION.eq(version))
                .and(T_KNOWLEDGE_CHUNK.PUBLISHED.isFalse())
                .execute();
        dsl.deleteFrom(T_DOCUMENT_INDEX_ALLOCATION)
                .where(T_DOCUMENT_INDEX_ALLOCATION.DOC_ID.eq(doc))
                .and(T_DOCUMENT_INDEX_ALLOCATION.PARSE_VERSION.eq(version))
                .and(T_DOCUMENT_INDEX_ALLOCATION.STATUS.eq("reserved"))
                .execute();
    }

    public void appendError(String doc, String kind, String error) {
        dsl.execute(
                "UPDATE t_knowledge_document SET processing_errors=processing_errors||?::jsonb WHERE id=?",
                encode(List.of(Map.of(
                        "kind", kind,
                        "message", com.documind.kb.schedule.KnowledgeLogSanitizer.sanitize(error)))),
                doc);
    }

    public List<Map<String, Object>> stages(String doc, long version) {
        var rows = dsl.select(
                        T_DOCUMENT_PROCESSING_STAGE.DOC_ID,
                        T_DOCUMENT_PROCESSING_STAGE.PARSE_VERSION,
                        T_DOCUMENT_PROCESSING_STAGE.STAGE,
                        T_DOCUMENT_PROCESSING_STAGE.STATUS,
                        T_DOCUMENT_PROCESSING_STAGE.DETAILS,
                        T_DOCUMENT_PROCESSING_STAGE.ERROR_MESSAGE,
                        T_DOCUMENT_PROCESSING_STAGE.STARTED_AT,
                        T_DOCUMENT_PROCESSING_STAGE.FINISHED_AT)
                .from(T_DOCUMENT_PROCESSING_STAGE)
                .where(T_DOCUMENT_PROCESSING_STAGE.DOC_ID.eq(doc))
                .and(T_DOCUMENT_PROCESSING_STAGE.PARSE_VERSION.eq(version))
                .orderBy(T_DOCUMENT_PROCESSING_STAGE.STARTED_AT, T_DOCUMENT_PROCESSING_STAGE.STAGE)
                .fetchMaps();
        for (var row : rows) {
            try {
                row.put("details", json.readTree(String.valueOf(row.get("details"))));
            } catch (java.io.IOException error) {
                throw new IllegalStateException("处理阶段数据无效", error);
            }
        }
        return rows;
    }
}
