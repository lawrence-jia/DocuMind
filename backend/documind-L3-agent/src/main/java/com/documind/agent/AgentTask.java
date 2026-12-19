package com.documind.agent;

import com.documind.rag.prompt.RagCitation;
import com.documind.rag.retrieval.RagEvidence.Vector;
import com.documind.rag.retrieval.RetrievalPipeline.Quality;
import com.documind.rag.service.AgentChat.Turn;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

/** Short-lived business state. No SDK object, credentials or process-local retrieval session crosses replicas. */
final class AgentTask {
    public Turn turn;
    public String session;
    public String run;
    public OffsetDateTime asOf;
    public List<Vector> hits = new ArrayList<>();
    public Map<String, String> excerpts = new LinkedHashMap<>();
    public List<String> queries = new ArrayList<>();
    public List<String> tools = new ArrayList<>();
    public List<String> shown = List.of();
    public String snapshot;
    public int evidenceBytes = 32_000;
    public String assessed;
    public Quality quality;
    public boolean finishOnly;
    public boolean needsAnswer;
    public String approved;
    public List<RagCitation> sources = List.of();
    @JsonIgnore String previous;

    AgentTask() {}

    AgentTask(Turn turn, String session) {
        this.turn = turn;
        this.session = session;
        asOf = OffsetDateTime.now(ZoneOffset.UTC);
    }

    String requestId() { return turn.taskId() + (finishOnly ? "-final" : ""); }

    void prepareAnswer() {
        finishOnly = true;
        needsAnswer = false;
        approved = null;
        run = null;
    }
}
