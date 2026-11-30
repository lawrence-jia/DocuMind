package com.documind.rag.controller;

import com.documind.foundation.context.UserContext;
import com.documind.foundation.dto.*;
import com.documind.rag.controller.dto.*;
import com.documind.rag.controller.vo.*;
import com.documind.rag.service.ConversationService;
import com.documind.rag.service.RagChatService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/conversations")
@RequiredArgsConstructor
public class ConversationController {
    private final ConversationService service;
    private final RagChatService chat;

    @GetMapping
    public Result<List<ConversationVO>> list(@Valid @ModelAttribute ConversationPageQuery page) {
        return Results.success(service.list(UserContext.requireUser().getUserId(), page.getPage(), page.getSize()));
    }

    @GetMapping("/{conversationId}/messages")
    public Result<List<ConversationMessageVO>> history(@PathVariable String conversationId,
                                                      @Valid @ModelAttribute ConversationPageQuery page) {
        return Results.success(service.history(UserContext.requireUser().getUserId(), conversationId,
                page.getPage(), page.getSize()));
    }

    @PutMapping("/{conversationId}")
    public Result<Void> rename(@PathVariable String conversationId, @Valid @RequestBody ConversationRenameRequest request) {
        service.rename(UserContext.requireUser().getUserId(), conversationId, request.title());
        return Results.success();
    }

    @DeleteMapping("/{conversationId}")
    public Result<Void> delete(@PathVariable String conversationId) {
        String userId = UserContext.requireUser().getUserId();
        service.delete(userId, conversationId);
        chat.cancelConversation(userId, conversationId);
        return Results.success();
    }
}
