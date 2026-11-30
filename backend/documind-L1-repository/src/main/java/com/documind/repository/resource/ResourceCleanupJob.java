package com.documind.repository.resource;

import lombok.RequiredArgsConstructor;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class ResourceCleanupJob {
    private final ResourceCatalog resources;

    @Scheduled(fixedDelayString = "${rag.resources.cleanup-delay-ms:60000}")
    public void clean() {
        resources.cleanup();
    }
}
