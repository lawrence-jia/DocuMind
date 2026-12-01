package com.documind.kb.service.impl;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Optional build-time enhancements, entirely separate from the zero-model chunker. */
@Data
@Component
@ConfigurationProperties(prefix = "rag.document.enrichment")
@JsonIgnoreProperties({"graph", "wiki", "wikiDebounceSeconds"})
public class ChunkEnrichmentProperties {
    private boolean summary = false;
    private boolean questions = false;
    private boolean autoTag = false, allowNewTags = true;
    private int finalizationTimeoutSeconds = 21600, maxTags = 5;
    private String modelId;
    private int questionsPerChunk = 3;
    private int maxInputChars = 24000;
    private int leaseSeconds = 600;
    private int maxAttempts = 3;

    public boolean enabled() {
        return summary || questions || autoTag;
    }
}
