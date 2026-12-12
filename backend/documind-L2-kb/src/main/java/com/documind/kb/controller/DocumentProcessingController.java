package com.documind.kb.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.documind.foundation.database.PageResult;
import com.documind.foundation.dto.*;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.mapper.*;
import com.documind.kb.ingestion.*;
import com.documind.kb.service.impl.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.RequiredArgsConstructor;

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
    private final DocumentProcessingRepository processingRepo;

    @GetMapping("/knowledge-base/docs/{id}/processing")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result<Map<String, Object>> processing(@PathVariable String id) {
        cn.dev33.satoken.stp.StpUtil.checkRole("admin");
        var doc = documents.selectById(id);
        if (doc == null) throw new ClientException("文档不存在");
        var result = new LinkedHashMap<String, Object>();
        var root = processingRepo.findChunkLogSummary(doc.getChunkTaskId(), id);
        long version = root.get("task_version") instanceof Number attempt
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
        result.put("images", processingRepo.countImageStatuses(id, version));
        result.put("imageErrors", processingRepo.findImageErrors(id, version));
        result.put("imageWarnings", processingRepo.countImageWarnings(id, version));
        result.put("tags", processingRepo.findDocumentTags(id, doc.getPublishedParseVersion()));
        return Results.success(result);
    }

    public record ProcessingTask(String id, String kind, String status, int attempts, String errorMessage) {}

    @GetMapping("/knowledge-base/docs/{id}/processing/tasks")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result<PageResult<ProcessingTask>> processingTasks(
            @PathVariable String id,
            @RequestParam long version,
            @RequestParam(defaultValue = "1") int current,
            @RequestParam(defaultValue = "20") int size) {
        StpUtil.checkRole("admin");
        if (documents.selectById(id) == null) throw new ClientException("文档不存在");
        return Results.success(processingRepo.findProcessingTasks(id, version, current, size));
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
        processingRepo.lockDefaultStorageScope();
        long used = processingRepo.sumDefaultUsedBytes();
        if (input.quotaBytes() > 0 && input.quotaBytes() < used)
            throw new ClientException("配额不能低于已占用和已预留空间");
        processingRepo.updateDefaultQuota(input.quotaBytes());
        return Results.success(storage.usage("default"));
    }
}
