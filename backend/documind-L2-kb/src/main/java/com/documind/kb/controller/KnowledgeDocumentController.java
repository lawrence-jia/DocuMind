package com.documind.kb.controller;


import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import com.documind.kb.controller.dto.KnowledgeDocumentUploadDTO;
import com.documind.kb.controller.vo.KnowledgeDocumentVO;
import com.documind.kb.service.KnowledgeDocumentService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;

@RestController
@RequiredArgsConstructor
@Validated
public class KnowledgeDocumentController {
    private final KnowledgeDocumentService documentService;

    private static final Map<String, String> CONTENT_TYPE_MAP = Map.ofEntries(
            Map.entry("pdf", "application/pdf"),
            Map.entry("markdown", "text/markdown"),
            Map.entry("md", "text/markdown"),
            Map.entry("txt", "text/plain"),
            Map.entry("csv", "text/csv;charset=utf-8"),
            Map.entry("xls", "application/vnd.ms-excel"),
            Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("svg", "image/svg+xml")
    );

    // consumes参数用来接收什么 Content-Type的请求体
    @PostMapping(value = "/knowledge-base/{kb-id}/docs/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<KnowledgeDocumentVO> upload(@PathVariable("kb-id") String kbId,
                                              // RequestPart注解来绑定multipart/form-data中某个 part
                                              @RequestPart(value = "file",required = false)MultipartFile file,
                                              // 作用是把请求参数（query string / 表单字段）按字段名绑定成一个对象，并把这个对象放进 Model 里
                                              @ModelAttribute KnowledgeDocumentUploadDTO requestParam){
        return Results.success(documentService.upload(kbId, requestParam, file));
    }

}
