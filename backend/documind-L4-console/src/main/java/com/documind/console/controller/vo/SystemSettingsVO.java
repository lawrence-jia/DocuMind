package com.documind.console.controller.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

public record SystemSettingsVO(Upload upload, Rag rag, AI ai) {
    public record Upload(long maxFileSize, long maxRequestSize) { }

    public record Rag(@JsonProperty("default") VectorDefaults defaultConfig,
                      Retrieval retrieval, QueryRewrite queryRewrite, Memory memory, Execution execution) { }
    public record VectorDefaults(int dimension) { }
    public record Retrieval(int topK, double maxDistance, int maxContextChars, int maxInputBytes, int maxOutputTokens) { }
    public record QueryRewrite(boolean enabled, int maxSearchQuestions) { }
    public record Memory(int historyKeepTurns, int maxHistoryChars, boolean summaryEnabled,
                         int summaryStartTurns, int summaryMaxChars) { }
    public record Execution(int maxConcurrentTasks, int maxQueuedTasks, int taskTimeoutSeconds, int maxAnswerChars) { }

    public record AI(ChatGroup chat, EmbeddingGroup embedding) { }
    public record ChatGroup(String defaultModel, List<ChatCandidate> candidates) { }
    public record ChatCandidate(String id, String protocol, String model, String serviceOrigin,
                                boolean enabled, boolean apiKeyConfigured) { }
    public record EmbeddingGroup(String defaultModel, List<EmbeddingCandidate> candidates) { }
    public record EmbeddingCandidate(String id, String provider, String model, String serviceOrigin,
                                     Integer dimension, Integer priority, boolean enabled) { }
}
