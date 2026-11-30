package com.documind.rag.attachment;

import lombok.RequiredArgsConstructor;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class ChatAttachmentCleanupJob {
    private final ChatAttachmentService service;

    @Scheduled(fixedDelayString = "${rag.resources.cleanup-delay-ms:60000}")
    public void clean() {
        service.expire();
    }
}
