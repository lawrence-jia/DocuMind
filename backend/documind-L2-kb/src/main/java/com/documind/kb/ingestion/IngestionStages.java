package com.documind.kb.ingestion;

import com.documind.kb.dao.entity.KnowledgeDocumentChunkLogDO;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class IngestionStages {
    private final JdbcTemplate jdbc;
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
        jdbc.update(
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
        if ("running".equals(state))
            jdbc.update(
                    "UPDATE t_knowledge_document SET processing_stage=? WHERE id=? AND chunk_version=? AND chunk_task_id=? AND deleted=0 AND status IN ('running','finalizing')",
                    stage,
                    task.getDocId(),
                    task.getTaskVersion(),
                    task.getId());
    }

    /** Terminate unfinished work for one attempt while the caller holds its document lock. */
    public void stopAttempt(KnowledgeDocumentChunkLogDO task, String state, String reason) {
        String doc = task.getDocId();
        long version = task.getTaskVersion();
        jdbc.update(
                """
                UPDATE t_document_processing_stage
                SET status=?, error_message=?, finished_at=CURRENT_TIMESTAMP
                WHERE doc_id=? AND parse_version=? AND status='running'
                """,
                state,
                com.documind.kb.schedule.KnowledgeLogSanitizer.sanitize(reason, 512),
                doc,
                version);
        for (String table :
                List.of(
                        "t_document_image_task",
                        "t_document_postprocess",
                        "t_document_enrichment_task")) {
            jdbc.update(
                    "UPDATE "
                            + table
                            + " SET status='cancelled',lease_token=NULL,lease_until=NULL"
                            + " WHERE doc_id=? AND parse_version=? AND status IN ('pending','running')",
                    doc,
                    version);
        }
        jdbc.update(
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
        var documents = jdbc.queryForList(
                """
                SELECT published_parse_version,chunk_version,status,enabled,deleted
                FROM t_knowledge_document WHERE id=? FOR UPDATE
                """,
                doc);
        if (!documents.isEmpty()) {
            var current = documents.get(0);
            if (Objects.equals(current.get("published_parse_version"), version)) return;
            if (onlyInactive
                    && Objects.equals(current.get("chunk_version"), version)
                    && Integer.valueOf(0).equals(current.get("deleted"))
                    && Integer.valueOf(1).equals(current.get("enabled"))
                    && ("running".equals(current.get("status")) || "finalizing".equals(current.get("status"))))
                return;
        }
        discardUnpublished(doc, version);
    }

    private void discardUnpublished(String doc, long version) {
        jdbc.update(
                """
                DELETE FROM t_knowledge_vector WHERE id IN (
                    SELECT id FROM t_knowledge_chunk WHERE doc_id=? AND parse_version=? AND published=FALSE)
                """,
                doc,
                version);
        jdbc.update(
                "DELETE FROM t_knowledge_chunk WHERE doc_id=? AND parse_version=? AND published=FALSE",
                doc,
                version);
        jdbc.update(
                "DELETE FROM t_document_index_allocation WHERE doc_id=? AND parse_version=? AND status='reserved'",
                doc,
                version);
    }

    public void appendError(String doc, String kind, String error) {
        jdbc.update(
                "UPDATE t_knowledge_document SET processing_errors=processing_errors||?::jsonb WHERE id=?",
                encode(
                        List.of(
                                Map.of(
                                        "kind",
                                        kind,
                                        "message",
                                        com.documind.kb.schedule.KnowledgeLogSanitizer.sanitize(
                                                error)))),
                doc);
    }

    public List<Map<String, Object>> stages(String doc, long version) {
        var rows =
                jdbc.queryForList(
                        "SELECT * FROM t_document_processing_stage WHERE doc_id=? AND parse_version=? ORDER BY started_at,stage",
                        doc,
                        version);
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
