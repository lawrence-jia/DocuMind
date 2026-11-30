package com.documind.rag.schedule;

import com.documind.rag.service.ChatTaskService;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class ChatTaskRecoveryJob {
    private final ChatTaskService tasks;

    @Scheduled(fixedDelayString = "${rag.chat.recovery-interval-ms:60000}")
    public void recoverExpired() {
        tasks.recoverExpired();
    }
}
