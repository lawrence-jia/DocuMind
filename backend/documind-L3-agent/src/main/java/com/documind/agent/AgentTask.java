package com.documind.agent;

import com.documind.rag.prompt.RagCitation;
import com.documind.rag.retrieval.RagRetrievalService.Selection;
import com.documind.rag.retrieval.RetrievalPipeline.Quality;
import com.documind.rag.service.AgentChat.JevDecision;
import com.documind.rag.service.AgentChat.Turn;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;

/** Short-lived business state. No SDK object, credentials or process-local retrieval session crosses replicas. */
final class AgentTask {
    public Turn turn;
    public String session;
    public String run;
    public OffsetDateTime asOf;
    public Selection selection = Selection.unranked(List.of());
    public int selectionLimit = 12;
    public boolean skipJev;
    public Map<String, String> excerpts = new LinkedHashMap<>();
    public List<String> queries = new ArrayList<>();
    public Set<String> keywords = new HashSet<>();
    public Set<String> seen = new HashSet<>();
    public int searchRounds;
    public int noProgressRounds;
    public boolean keywordTried;
    public boolean readTried;
    public List<String> tools = new ArrayList<>();
    public List<String> shown = List.of();
    public String snapshot;
    public JevDecision jev;
    public String assessed;
    public Quality quality;
    public boolean stalled;
    public String approved;
    /** Finalize hook outcome, retained for trace/debugging without exposing the raw answer. */
    public String finishReason;
    public boolean answerReviewAttempted;
    public boolean answerReviewPassed;
    public List<RagCitation> sources = List.of();
    @JsonIgnore String previous;

    AgentTask() {}

    AgentTask(Turn turn, String session) {
        this.turn = turn;
        this.session = session;
        asOf = OffsetDateTime.now(ZoneOffset.UTC);
    }
}
