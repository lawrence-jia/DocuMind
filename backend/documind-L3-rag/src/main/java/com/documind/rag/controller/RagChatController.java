package com.documind.rag.controller;

import com.documind.foundation.context.UserContext;
import com.documind.foundation.dto.*;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.rag.controller.dto.RagChatRequest;
import com.documind.rag.controller.vo.KnowledgeBaseOption;
import jakarta.validation.Valid;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import com.documind.rag.service.ChatTaskService;
import com.documind.rag.service.RagChatService;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.util.List;

@RestController
@RequiredArgsConstructor
public class RagChatController {
    private final KnowledgeBaseCatalog catalog;
    private final RagChatService chat;

    @GetMapping("/rag/knowledge-bases")
    public Result<List<KnowledgeBaseOption>> knowledgeBases() {
        UserContext.requireUser();
        return Results.success(catalog.listReady().stream().map(kb -> new KnowledgeBaseOption(kb.id(), kb.name())).toList());
    }

    @GetMapping("/rag/v3/modes")
    public Result<List<String>> modes() {
        UserContext.requireUser();
        return Results.success(chat.agentEnabled() ? List.of("QUICK", "AGENT") : List.of("QUICK"));
    }

    @PostMapping(value = "/rag/v3/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@Valid @RequestBody RagChatRequest request, HttpServletResponse response) {
        var started = chat.start(UserContext.requireUser().getUserId(), request);
        if (started.emitter() == null) throw new AlreadyAccepted(started.registration());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache, no-store, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        return started.emitter();
    }

    @GetMapping(value = "/rag/v3/resume", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter resume(@RequestParam String taskId, HttpServletResponse response) {
        if (taskId.isBlank() || taskId.length() > 20)
            throw new com.documind.foundation.exceptions.ClientException("任务 ID 无效");
        var emitter = chat.resume(UserContext.requireUser().getUserId(), taskId);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache, no-store, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        return emitter;
    }

    @PostMapping("/rag/v3/stop")
    public Result<Void> stop(@RequestParam String taskId) {
        if (taskId.isBlank() || taskId.length() > 20)
            throw new com.documind.foundation.exceptions.ClientException("任务 ID 无效");
        chat.stop(UserContext.requireUser().getUserId(), taskId);
        return Results.success();
    }

    @ExceptionHandler(RagChatService.Busy.class)
    public ResponseEntity<Result<Void>> busy(RagChatService.Busy busy) {
        var result = new Result<Void>().setCode("RAG_BUSY").setMessage(busy.getMessage());
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header(HttpHeaders.RETRY_AFTER, "1")
                .contentType(MediaType.APPLICATION_JSON).body(result);
    }

    @ExceptionHandler(AlreadyAccepted.class)
    public ResponseEntity<Result<ChatTaskService.Registration>> alreadyAccepted(AlreadyAccepted accepted) {
        var result = new Result<ChatTaskService.Registration>().setCode("RAG_REQUEST_EXISTS")
                .setMessage("本请求已受理，请查看现有会话记录，不要重复生成").setData(accepted.registration);
        return ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON).body(result);
    }

    private static final class AlreadyAccepted extends RuntimeException {
        private final ChatTaskService.Registration registration;
        private AlreadyAccepted(ChatTaskService.Registration registration) { this.registration = registration; }
    }
}
