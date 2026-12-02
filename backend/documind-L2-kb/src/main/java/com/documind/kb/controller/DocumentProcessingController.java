package com.documind.kb.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.documind.foundation.dto.*;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.mapper.*;
import com.documind.kb.ingestion.*;
import com.documind.kb.schedule.KnowledgeLogSanitizer;
import com.documind.kb.service.impl.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.RequiredArgsConstructor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** Administrative views contain provenance and task state, never leases or model credentials. */
@RestController
@RequiredArgsConstructor
public class DocumentProcessingController {
    private final KnowledgeDocumentMapper documents;
    private final DocumentPostprocessingService post;
    private final KnowledgeDocumentTaskService taskService;
    private final IngestionStages stages;
    private final IndexStorageLedger storage;
    private final JdbcTemplate jdbc;

    private static final String PROCESSING_TASKS = """
            WITH tasks AS (
                SELECT id, kind, status, attempts, error_message, create_time
                FROM t_document_enrichment_task WHERE doc_id=? AND parse_version=?
                UNION ALL
                SELECT id, 'image', status, attempts, error_message, create_time
                FROM t_document_image_task WHERE doc_id=? AND parse_version=?
            )
            """;

    @GetMapping("/knowledge-base/docs/{id}/processing")
    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ)
    public Result<Map<String, Object>> processing(@PathVariable String id) {
        cn.dev33.satoken.stp.StpUtil.checkRole("admin");
        var doc = documents.selectById(id);
        if (doc == null) throw new ClientException("文档不存在");
        var result = new LinkedHashMap<String, Object>();
        var root =
                jdbc
                        .queryForList(
                                """
                SELECT task_version, status, error_message FROM t_knowledge_document_chunk_log
                WHERE id=? AND doc_id=?
                """,
                                doc.getChunkTaskId(),
                                id)
                        .stream()
                        .findFirst()
                        .orElse(Map.of());
        long version =
                root.get("task_version") instanceof Number attempt
                        ? attempt.longValue()
                        : Objects.requireNonNullElse(doc.getChunkVersion(), 0L);
        result.put("status", doc.getStatus());
        result.put("stage", doc.getProcessingStage());
        result.put("pending", doc.getPendingSubtasksCount());
        result.put("summary", doc.getSummary());
        result.put("profile", doc.getSummaryProfile());
        result.put("errors", doc.getProcessingErrors());
        result.put("errorMessage", root.get("error_message"));
        result.put("version", version);
        result.put("stages", stages.stages(id, version));
        result.put("tasks", post.tasks(id, version));
        result.put(
                "images",
                jdbc.queryForList(
                        """
                SELECT status, count(*) AS count
                FROM t_document_image_task WHERE doc_id=? AND parse_version=? GROUP BY status
                """,
                        id,
                        version));
        result.put(
                "imageErrors",
                jdbc.queryForList(
                        """
                SELECT DISTINCT error_message FROM t_document_image_task
                WHERE doc_id=? AND parse_version=? AND status='failed' AND error_message IS NOT NULL
                ORDER BY error_message LIMIT 5
                """,
                        String.class,
                        id,
                        version));
        result.put(
                "imageWarnings",
                jdbc.queryForObject(
                        """
                SELECT count(*) FROM t_document_image_task WHERE doc_id=? AND parse_version=?
                  AND status='success'
                  AND (result_json->>'caption_status'='unconfigured'
                       OR CASE WHEN jsonb_typeof(result_json->'errors')='array'
                               THEN jsonb_array_length(result_json->'errors')>0 ELSE FALSE END)
                """,
                        Integer.class,
                        id,
                        version));
        result.put(
                "tags",
                jdbc.queryForList(
                        "SELECT t.id,t.name FROM t_document_tag dt JOIN t_knowledge_tag t ON t.id=dt.tag_id WHERE dt.doc_id=? AND dt.parse_version=?",
                        id,
                        doc.getPublishedParseVersion()));
        return Results.success(result);
    }

    public record ProcessingTask(String id, String kind, String status, int attempts, String errorMessage) {}

    @GetMapping("/knowledge-base/docs/{id}/processing/tasks")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result<Page<ProcessingTask>> processingTasks(@PathVariable String id, @RequestParam long version,
            @RequestParam(defaultValue = "1") int current, @RequestParam(defaultValue = "20") int size) {
        StpUtil.checkRole("admin");
        if (documents.selectById(id) == null) throw new ClientException("文档不存在");
        var page = new Page<ProcessingTask>(Math.max(1, current), Math.max(1, Math.min(size, 100)));
        page.setTotal(jdbc.queryForObject(PROCESSING_TASKS + "SELECT count(*) FROM tasks", Long.class,
                id, version, id, version));
        page.setRecords(jdbc.query(PROCESSING_TASKS + """
                SELECT id, kind, status, attempts, error_message FROM tasks
                ORDER BY create_time DESC, id DESC, kind
                LIMIT ? OFFSET ?
                """, (row, index) -> new ProcessingTask(row.getString("id"), row.getString("kind"),
                row.getString("status"), row.getInt("attempts"),
                KnowledgeLogSanitizer.sanitize(row.getString("error_message"))),
                id, version, id, version, page.getSize(), page.offset()));
        return Results.success(page);
    }

    @PostMapping("/knowledge-base/docs/{id}/cancel-processing")
    public Result<Void> cancel(
            @PathVariable String id, @RequestParam(required = false) Long version) {
        cn.dev33.satoken.stp.StpUtil.checkRole("admin");
        taskService.cancelAttempt(id, version, "用户取消处理");
        return Results.success();
    }

    @GetMapping("/knowledge-base/storage-quota")
    public Result<IndexStorageLedger.Usage> quota() {
        cn.dev33.satoken.stp.StpUtil.checkRole("admin");
        return Results.success(storage.usage("default"));
    }

    public record Quota(@NotNull @PositiveOrZero Long quotaBytes) {}

    @PutMapping("/knowledge-base/storage-quota")
    @Transactional
    public Result<IndexStorageLedger.Usage> quota(@Valid @RequestBody Quota input) {
        cn.dev33.satoken.stp.StpUtil.checkRole("admin");
        jdbc.queryForObject(
                "SELECT quota_bytes FROM t_index_storage_scope WHERE id='default' FOR UPDATE",
                Long.class);
        long used =
                jdbc.queryForObject(
                        "SELECT COALESCE(sum(bytes),0) FROM t_document_index_allocation WHERE scope_id='default'",
                        Long.class);
        if (input.quotaBytes() > 0 && input.quotaBytes() < used)
            throw new ClientException("配额不能低于已占用和已预留空间");
        jdbc.update(
                "UPDATE t_index_storage_scope SET quota_bytes=? WHERE id='default'",
                input.quotaBytes());
        return Results.success(storage.usage("default"));
    }
}
