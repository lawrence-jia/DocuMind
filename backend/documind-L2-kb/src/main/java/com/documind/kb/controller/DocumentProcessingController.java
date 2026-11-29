package com.documind.kb.controller;

import com.documind.foundation.dto.*;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.mapper.*;
import com.documind.kb.ingestion.*;
import com.documind.kb.service.impl.*;

import lombok.RequiredArgsConstructor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** Administrative views contain provenance and task state, never leases or model credentials. */
@RestController
@RequiredArgsConstructor
public class DocumentProcessingController {
    private final KnowledgeDocumentMapper documents;
    private final KnowledgeBaseMapper bases;
    private final DocumentPostprocessingService post;
    private final WikiIngestionService wiki;
    private final KnowledgeDocumentTaskService taskService;
    private final IngestionStages stages;
    private final IndexStorageLedger storage;
    private final JdbcTemplate jdbc;

    @GetMapping("/knowledge-base/docs/{id}/processing")
    @Transactional(
            readOnly = true,
            isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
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
                        version));
        return Results.success(result);
    }

    @PostMapping("/knowledge-base/docs/{id}/cancel-processing")
    public Result<Void> cancel(
            @PathVariable String id, @RequestParam(required = false) Long version) {
        cn.dev33.satoken.stp.StpUtil.checkRole("admin");
        taskService.cancelAttempt(id, version, "用户取消处理");
        return Results.success();
    }

    @GetMapping("/knowledge-base/{id}/wiki")
    public Result<List<Map<String, Object>>> wiki(@PathVariable String id) {
        requireBase(id);
        return Results.success(wiki.pages(id));
    }

    @GetMapping("/knowledge-base/{id}/tags")
    public Result<List<Map<String, Object>>> tags(@PathVariable String id) {
        requireBase(id);
        return Results.success(
                jdbc.queryForList(
                        "SELECT t.id,t.name,count(d.id) document_count FROM t_knowledge_tag t LEFT JOIN t_document_tag dt ON dt.tag_id=t.id LEFT JOIN t_knowledge_document d ON d.id=dt.doc_id AND d.deleted=0 AND d.enabled=1 AND d.chunk_version=dt.parse_version WHERE t.kb_id=? GROUP BY t.id ORDER BY t.name",
                        id));
    }

    @GetMapping("/knowledge-base/{id}/extracted-graph")
    public Result<Map<String, Object>> graph(@PathVariable String id) {
        requireBase(id);
        String guard =
                " JOIN t_knowledge_document d ON d.id=g.doc_id AND d.kb_id=g.kb_id JOIN t_knowledge_chunk c ON c.id=g.chunk_id AND c.doc_id=d.id WHERE g.kb_id=? AND d.deleted=0 AND d.enabled=1 AND c.deleted=0 AND c.enabled=1 AND c.published=TRUE AND c.parse_version=d.chunk_version ";
        return Results.success(
                Map.of(
                        "nodes",
                        jdbc.queryForList(
                                "SELECT g.*"
                                        + guard.replace(
                                                " JOIN t_knowledge_document",
                                                " FROM t_knowledge_graph_node g JOIN t_knowledge_document")
                                        + "ORDER BY g.name_key LIMIT 1000",
                                id),
                        "relations",
                        jdbc.queryForList(
                                "SELECT g.*"
                                        + guard.replace(
                                                " JOIN t_knowledge_document",
                                                " FROM t_knowledge_graph_relation g JOIN t_knowledge_document")
                                        + "ORDER BY g.source_key,g.target_key LIMIT 2000",
                                id)));
    }

    @GetMapping("/knowledge-base/storage-quota")
    public Result<Map<String, Object>> quota() {
        cn.dev33.satoken.stp.StpUtil.checkRole("admin");
        return Results.success(storage.usage("default"));
    }

    public record Quota(long quotaBytes) {}

    @PutMapping("/knowledge-base/storage-quota")
    @Transactional
    public Result<Void> quota(@RequestBody Quota input) {
        cn.dev33.satoken.stp.StpUtil.checkRole("admin");
        if (input.quotaBytes() < 0) throw new ClientException("配额不能为负数");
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
        return Results.success();
    }

    private void requireBase(String id) {
        cn.dev33.satoken.stp.StpUtil.checkRole("admin");
        if (bases.selectById(id) == null) throw new ClientException("知识库不存在");
    }
}
