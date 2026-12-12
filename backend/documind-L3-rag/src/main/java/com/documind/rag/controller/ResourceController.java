package com.documind.rag.controller;

import com.documind.foundation.context.UserContext;
import com.documind.foundation.dto.*;
import com.documind.foundation.exceptions.ClientException;
import com.documind.rag.attachment.ResourceAccessService;
import com.documind.repository.resource.ResourceCatalog;
import com.documind.repository.resource.StoredResource;

import jakarta.servlet.http.HttpServletResponse;

import lombok.RequiredArgsConstructor;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.*;

@RestController
@RequiredArgsConstructor
public class ResourceController {
    private final ResourceCatalog resources;
    private final ResourceAccessService access;

    @GetMapping("/resources/{handle}/content")
    public void content(
            @PathVariable String handle,
            @RequestParam(defaultValue = "false") boolean download,
            HttpServletResponse response)
            throws Exception {
        send(
                access.require(UserContext.requireUser().getUserId(), "resource://" + handle),
                download,
                response);
    }

    private void send(StoredResource resource, boolean download, HttpServletResponse response)
            throws Exception {
        boolean inline =
                !download
                        && Set.of(
                                        "image/png",
                                        "image/jpeg",
                                        "image/gif",
                                        "image/webp",
                                        "image/bmp",
                                        "application/pdf")
                                .contains(resource.getMimeType());
        response.setContentType(resource.getMimeType());
        response.setContentLengthLong(resource.getSize());
        response.setHeader(
                "Content-Disposition",
                (inline ? ContentDisposition.inline() : ContentDisposition.attachment())
                        .filename(resource.getOriginalName(), StandardCharsets.UTF_8)
                        .build()
                        .toString());
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Content-Security-Policy", "sandbox; default-src 'none'");
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        try (var source = resources.open(resource)) {
            org.springframework.util.StreamUtils.copy(source, response.getOutputStream());
        }
    }

    @ExceptionHandler(ClientException.class)
    public ResponseEntity<Result<Void>> denied() {
        return ResponseEntity.status(404)
                .body(
                        new Result<Void>()
                                .setCode("RESOURCE_UNAVAILABLE")
                                .setMessage("资源不存在、已过期或无权访问"));
    }
}
