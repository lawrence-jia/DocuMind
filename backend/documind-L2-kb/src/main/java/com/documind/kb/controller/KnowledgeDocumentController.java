package com.documind.kb.controller;

import cn.dev33.satoken.stp.StpUtil;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import com.documind.kb.controller.dto.KnowledgeDocumentGovernanceRequest;
import com.documind.kb.controller.dto.KnowledgeDocumentPageRequest;
import com.documind.kb.controller.dto.KnowledgeDocumentUpdateRequest;
import com.documind.kb.controller.dto.KnowledgeDocumentUploadDTO;
import com.documind.kb.controller.vo.KnowledgeDocumentChunkLogVO;
import com.documind.kb.controller.vo.KnowledgeDocumentSearchVO;
import com.documind.kb.controller.vo.KnowledgeDocumentVO;
import com.documind.kb.service.KnowledgeDocumentService;
import com.documind.repository.storage.FileStorageService;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.util.StreamUtils;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 知识库文档管理控制器
 */
@RestController
@RequiredArgsConstructor
@Validated
public class KnowledgeDocumentController {

    private final KnowledgeDocumentService documentService;
    private final FileStorageService fileStorageService;
    private final com.documind.doc.parser.DocumentExtractor documentParser;
    private final com.documind.kb.dao.mapper.KnowledgeDocumentScheduleExecMapper scheduleExecutions;
    private final com.documind.kb.dao.mapper.KnowledgeDocumentMapper documents;
    private final com.documind.kb.service.impl.KnowledgeDocumentExtractionService extractions;

    /** 仅返回管理诊断字段，不暴露租约令牌和文件对象键。 */
    @GetMapping("/knowledge-base/docs/{docId}/schedule-executions")
    public Result<IPage<ScheduleExecutionView>> scheduleExecutions(@PathVariable String docId,
            @RequestParam(defaultValue="1") long current,@RequestParam(defaultValue="20") long size) {
        cn.dev33.satoken.stp.StpUtil.checkRole("admin");
        documentService.get(docId);
        var page = scheduleExecutions.selectPage(new Page<>(Math.max(1,current),Math.max(1,Math.min(size,100))),
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.documind.kb.dao.entity.KnowledgeDocumentScheduleExecDO>()
                    .eq(com.documind.kb.dao.entity.KnowledgeDocumentScheduleExecDO::getDocId,docId)
                    .orderByDesc(com.documind.kb.dao.entity.KnowledgeDocumentScheduleExecDO::getStartTime));
        return Results.success(page.convert(row -> new ScheduleExecutionView(row.getId(),row.getStatus(),
                com.documind.kb.schedule.KnowledgeLogSanitizer.sanitize(row.getMessage()),row.getStartTime(),row.getEndTime())));
    }
    public record ScheduleExecutionView(String id,String status,String message,java.util.Date startTime,java.util.Date endTime) { }


    @GetMapping("/knowledge-base/docs/parsing-capabilities")
    public Result<Map<String, Object>> parsingCapabilities() {
        return Results.success(documentParser.capabilities());
    }


    /** 仅允许已知被动格式内联；HTML/SVG 和未知格式默认下载。 */
    private static final java.util.Set<String> INLINE_FILE_TYPES = java.util.Set.of("pdf", "png", "jpg", "jpeg", "gif", "webp", "bmp");

    private static final Map<String, String> CONTENT_TYPE_MAP = Map.ofEntries(
            Map.entry("pdf", "application/pdf"),
            Map.entry("doc", "application/msword"),
            Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry("ppt", "application/vnd.ms-powerpoint"),
            Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
            Map.entry("html", "text/html;charset=utf-8"),
            Map.entry("rtf", "application/rtf"),
            Map.entry("odt", "application/vnd.oasis.opendocument.text"),
            Map.entry("ods", "application/vnd.oasis.opendocument.spreadsheet"),
            Map.entry("odp", "application/vnd.oasis.opendocument.presentation"),
            Map.entry("markdown", "text/markdown"),
            Map.entry("md", "text/markdown"),
            Map.entry("txt", "text/plain"),
            Map.entry("csv", "text/csv;charset=utf-8"),
            Map.entry("xls", "application/vnd.ms-excel"),
            Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"),
            Map.entry("bmp", "image/bmp"), Map.entry("tiff", "image/tiff"),
            Map.entry("json", "application/json"), Map.entry("epub", "application/epub+zip"),
            Map.entry("svg", "image/svg+xml")
    );

    /**
     * 上传并接入文档（本地文件或远程 URL）
     */
    @PostMapping(value = "/knowledge-base/{kb-id}/docs/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<KnowledgeDocumentVO> upload(@PathVariable("kb-id") String kbId,
                                              @RequestPart(value = "file", required = false) MultipartFile file,
                                              @ModelAttribute KnowledgeDocumentUploadDTO requestParam) {
        return Results.success(documentService.upload(kbId, requestParam, file));
    }

    /**
     * 触发异步分块任务
     */
    @PostMapping("/knowledge-base/docs/{doc-id}/chunk")
    public Result<Void> startChunk(@PathVariable("doc-id") String docId) {
        documentService.startChunk(docId);
        return Results.success();
    }

    @GetMapping("/knowledge-base/{kbId}/docs/stale")
    public Result<java.util.List<KnowledgeDocumentService.StaleDocument>> staleDocuments(
            @PathVariable String kbId, @RequestParam(required = false) String stage) {
        StpUtil.checkRole("admin");
        return Results.success(documentService.staleDocuments(kbId, stage));
    }

    @PostMapping("/knowledge-base/docs/{docId}/reprocess")
    public Result<KnowledgeDocumentService.ReprocessTask> reprocess(
            @PathVariable String docId, @RequestParam(required = false) String stage) {
        StpUtil.checkRole("admin");
        return Results.success(documentService.reprocess(docId, stage));
    }

    /**
     * 删除文档
     */
    @DeleteMapping("/knowledge-base/docs/{doc-id}")
    public Result<Void> delete(@PathVariable("doc-id") String docId) {
        documentService.delete(docId);
        return Results.success();
    }

    /**
     * 查询文档详情
     */
    @GetMapping("/knowledge-base/docs/{docId}")
    public Result<KnowledgeDocumentVO> get(@PathVariable String docId) {
        return Results.success(documentService.get(docId));
    }

    /**
     * 更新文档基本信息
     */
    @PutMapping("/knowledge-base/docs/{docId}")
    public Result<Void> update(@PathVariable String docId,
                               @RequestBody KnowledgeDocumentUpdateRequest requestParam) {
        documentService.update(docId, requestParam);
        return Results.success();
    }

    @PutMapping("/knowledge-base/docs/{docId}/governance")
    public Result<Void> updateGovernance(@PathVariable String docId,
                                        @RequestBody KnowledgeDocumentGovernanceRequest request) {
        documentService.updateGovernance(docId, request);
        return Results.success();
    }

    /**
     * 分页查询知识库下的文档列表
     */
    @GetMapping("/knowledge-base/{kb-id}/docs")
    public Result<IPage<KnowledgeDocumentVO>> page(@PathVariable("kb-id") String kbId,
                                                   KnowledgeDocumentPageRequest requestParam) {
        return Results.success(documentService.page(kbId, requestParam));
    }

    /**
     * 全局关键字检索文档（自动补全/建议）
     */
    @GetMapping("/knowledge-base/docs/search")
    public Result<List<KnowledgeDocumentSearchVO>> search(@RequestParam(value = "keyword", required = false) String keyword,
                                                          @RequestParam(value = "limit", defaultValue = "8") int limit) {
        return Results.success(documentService.search(keyword, limit));
    }

    /**
     * 启用或禁用文档
     */
    @PatchMapping("/knowledge-base/docs/{docId}/enable")
    public Result<Void> enable(@PathVariable String docId,
                               @RequestParam("value") boolean enabled) {
        documentService.enable(docId, enabled);
        return Results.success();
    }

    /**
     * 查询文档分块处理日志
     */
    @GetMapping("/knowledge-base/docs/{docId}/chunk-logs")
    public Result<IPage<KnowledgeDocumentChunkLogVO>> getChunkLogs(@PathVariable String docId,
                                                                   Page<KnowledgeDocumentChunkLogVO> page) {
        return Results.success(documentService.getChunkLogs(docId, page));
    }

    /**
     * 预览文档文本内容
     */
    @GetMapping("/knowledge-base/docs/{docId}/preview")
    public Result<String> preview(@PathVariable String docId) {
        return Results.success(documentService.preview(docId));
    }

    public record ChunkPreviewRequest(String strategy,String config) {}
    public record PreviewSlice(String content,int start,int end,String contextHeader,int parentIndex,String contextBody,java.util.List<java.util.Map<String,Object>> sourceLocators) {}
    public record ChunkPreview(java.util.List<PreviewSlice> children,java.util.List<PreviewSlice> parents,int childCount,int parentCount,com.documind.doc.chunk.blockaware.AdaptiveSplitter.Diagnostics diagnostics) {}
    @PostMapping("/knowledge-base/docs/{docId}/chunk-preview")
    public Result<ChunkPreview> chunkPreview(@PathVariable String docId,@RequestBody(required=false) ChunkPreviewRequest request) {
        documentService.get(docId);var document=documents.selectById(docId);
        if(document==null)throw new com.documind.foundation.exceptions.ClientException("文档不存在");
        var chunker=new com.documind.doc.chunk.blockaware.DocumentChunkingService(new com.fasterxml.jackson.databind.ObjectMapper());
        var config=chunker.resolve(request==null || request.strategy()==null?document.getChunkStrategy():request.strategy(),request==null || request.config()==null?document.getChunkConfig():request.config());
        var result=chunker.splitDocument(extractions.extract(document,false).document(),config.options());
        var source=new com.documind.doc.parser.SourceIndex(result.document());
        java.util.function.Function<com.documind.doc.chunk.blockaware.DocumentChunkingService.Slice,PreviewSlice> view=row->new PreviewSlice(row.content(),row.start(),row.end(),row.contextHeader(),row.parentIndex(),row.contextBody(),source.locators(row.start(),row.end()));
        return Results.success(new ChunkPreview(result.slices().stream().limit(200).map(view).toList(),result.parents().stream().limit(200).map(view).toList(),result.slices().size(),result.parents().size(),result.diagnostics()));
    }

    /** Inspect extraction independently of chunking and embedding. */
    @PostMapping("/knowledge-base/docs/{docId}/parse")
    public Result<com.documind.kb.service.impl.KnowledgeDocumentExtractionService.View> parse(
            @PathVariable String docId, @RequestParam(defaultValue="false") boolean force) {
        documentService.get(docId);
        var document = documents.selectById(docId);
        if (document == null) throw new com.documind.foundation.exceptions.ClientException("文档不存在");
        if (force && ("running".equals(document.getStatus()) || "finalizing".equals(document.getStatus()))) throw new com.documind.foundation.exceptions.ClientException("处理中的文档暂不能重新提取");
        return Results.success(extractions.extract(document, force));
    }

    @GetMapping("/knowledge-base/docs/{docId}/extractions/{extractionId}/assets/{assetId}")
    public void asset(@PathVariable String docId, @PathVariable String extractionId,
                      @PathVariable String assetId, HttpServletResponse response) throws Exception {
        documentService.get(docId);
        var asset = extractions.asset(docId, extractionId, assetId);
        response.setContentType(asset.mimeType());
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Content-Security-Policy", "sandbox; default-src 'none'");
        response.setHeader("Cache-Control", "private, no-store");
        response.getOutputStream().write(asset.content());
    }

    /**
     * 下载或查看文档源文件
     */
    @GetMapping("/knowledge-base/docs/{docId}/file")
    public void file(@PathVariable String docId, HttpServletResponse response) throws Exception {
        KnowledgeDocumentVO doc = documentService.get(docId);
        String fileType = doc.getFileType() != null ? doc.getFileType().toLowerCase() : "";
        String contentType = CONTENT_TYPE_MAP.getOrDefault(fileType, "application/octet-stream");
        response.setContentType(contentType);
        response.setHeader("X-Content-Type-Options", "nosniff");
        // 即使客户端尝试渲染附件，也不得让主动内容获得应用源权限或执行脚本。
        response.setHeader("Content-Security-Policy", "sandbox; default-src 'none'; base-uri 'none'; form-action 'none'");
        response.setHeader("Cache-Control", "private, no-store");
        var disposition = INLINE_FILE_TYPES.contains(fileType) ? ContentDisposition.inline() : ContentDisposition.attachment();
        response.setHeader("Content-Disposition", disposition
                .filename(doc.getDocName(), StandardCharsets.UTF_8)
                .build()
                .toString());
        try (InputStream in = fileStorageService.openStream(doc.getFileUrl())) {
            StreamUtils.copy(in, response.getOutputStream());
        }
    }
}
