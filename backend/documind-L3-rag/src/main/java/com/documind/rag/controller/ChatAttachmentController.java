package com.documind.rag.controller;

import com.documind.doc.parser.DocumentExtraction;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.dto.*;
import com.documind.rag.attachment.*;

import lombok.RequiredArgsConstructor;

import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/chat/attachments")
@RequiredArgsConstructor
public class ChatAttachmentController {
    private final ChatAttachmentService service;

    @PostMapping
    public Result<AttachmentView> upload(@RequestPart("file") MultipartFile file) throws Exception {
        return Results.success(service.upload(UserContext.requireUser().getUserId(), file));
    }

    @GetMapping("/{id}")
    public Result<AttachmentView> get(@PathVariable String id) {
        return Results.success(
                AttachmentView.of(service.requireOwned(UserContext.requireUser().getUserId(), id)));
    }

    @GetMapping("/{id}/extraction")
    public Result<DocumentExtraction> extraction(@PathVariable String id) {
        return Results.success(service.extraction(UserContext.requireUser().getUserId(), id));
    }

    @DeleteMapping("/{id}")
    public Result<Void> remove(@PathVariable String id) {
        service.remove(UserContext.requireUser().getUserId(), id);
        return Results.success();
    }
}
