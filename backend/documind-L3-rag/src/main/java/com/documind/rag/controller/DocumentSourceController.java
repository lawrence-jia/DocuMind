package com.documind.rag.controller;

import com.documind.doc.parser.BuiltinParserEngine;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import com.documind.identity.dao.mapper.UserMapper;
import com.documind.kb.dao.mapper.*;
import com.documind.kb.multimodal.ImageTask;
import com.documind.repository.storage.FileStorageService;

import jakarta.servlet.http.HttpServletResponse;

import lombok.RequiredArgsConstructor;

import org.springframework.web.bind.annotation.*;

import java.util.*;

/** Authenticated, source-version-bound rendering; passive JPEG cannot run uploaded PDF content. */
@RestController
@RequiredArgsConstructor
public class DocumentSourceController {
    private final KnowledgeDocumentMapper documents;
    private final KnowledgeBaseMapper bases;
    private final UserMapper users;
    private final FileStorageService storage;
    private final BuiltinParserEngine builtin;
    private final DocumentImageTaskMapper images;

    @GetMapping("/sources/docs/{id}/pages/{page}")
    public void page(
            @PathVariable String id,
            @PathVariable int page,
            @RequestParam String hash,
            HttpServletResponse response)
            throws Exception {
        var document = require(id);
        if (!"pdf".equals(document.getFileType())
                || page < 1
                || hash.isBlank()
                || !hash.equals(document.getFileHash()))
            throw new ClientException("原件版本已变化，请重新检索后查看");
        byte[] jpeg;
        try (var input = storage.openStream(document.getFileUrl())) {
            jpeg = builtin.renderPage(input, document.getDocName(), page);
        }
        var current = require(id);
        if (!Objects.equals(hash, current.getFileHash())
                || !Objects.equals(document.getFileUrl(), current.getFileUrl()))
            throw new ClientException("原件版本已变化，请重新检索后查看");
        response.setContentType("image/jpeg");
        response.setContentLength(jpeg.length);
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Content-Security-Policy", "sandbox; default-src 'none'");
        response.getOutputStream().write(jpeg);
    }

    @GetMapping("/sources/docs/{id}/image-tasks")
    public com.documind.foundation.dto.Result<List<ImageTask>> tasks(@PathVariable String id) {
        require(id);
        return com.documind.foundation.dto.Results.success(images.forDocument(id));
    }

    @ExceptionHandler(ClientException.class)
    public org.springframework.http.ResponseEntity<com.documind.foundation.dto.Result<Void>>
            unavailable() {
        return org.springframework.http.ResponseEntity.status(404)
                .body(
                        new com.documind.foundation.dto.Result<Void>()
                                .setCode("SOURCE_UNAVAILABLE")
                                .setMessage("来源不存在、无权访问或原件版本已变化"));
    }

    private com.documind.kb.dao.entity.KnowledgeDocumentDO require(String id) {
        var user = users.selectById(UserContext.requireUser().getUserId());
        var document = documents.selectById(id);
        var base = document == null ? null : bases.selectById(document.getKbId());
        if (user == null
                || document == null
                || base == null
                || !("admin".equals(user.getRole())
                        || Integer.valueOf(1).equals(document.getEnabled())
                                && "ready".equals(base.getInitStatus())))
            throw new ClientException("来源不存在或无权访问");
        return document;
    }
}
