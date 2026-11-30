package com.documind.kb.service.impl;

import lombok.Data;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Optional build-time enhancements, entirely separate from the zero-model chunker. */
@Data
@Component
@ConfigurationProperties(prefix = "rag.document.enrichment")
public class ChunkEnrichmentProperties {
    private boolean summary = false;
    private boolean questions = false;
    private boolean graph = false;
    private boolean autoTag = false, wiki = false, allowNewTags = true;
    private int wikiDebounceSeconds = 15, finalizationTimeoutSeconds = 21600, maxTags = 5;
    private String modelId;
    private int questionsPerChunk = 3;
    private int maxInputChars = 24000;
    private int leaseSeconds = 600;
    private int maxAttempts = 3;

    public boolean enabled() {
        return summary || questions || graph || autoTag || wiki;
    }
}
