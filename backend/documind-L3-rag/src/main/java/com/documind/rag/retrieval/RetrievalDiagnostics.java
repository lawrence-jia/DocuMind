package com.documind.rag.retrieval;

import com.documind.kb.service.RetrievalPatchService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Per-request ordered snapshots. Bodies are kept only in the final prompt citations. */
public class RetrievalDiagnostics {
    private final Integer candidateBudget;
    private boolean capture = true;
    private String prefix = "";
    private double agreement;
    private int samples;

    public static RetrievalDiagnostics online(boolean capture) {
        var diagnostics = new RetrievalDiagnostics();
        diagnostics.capture = capture;
        return diagnostics;
    }

    void beginFollowUp() {
        prefix = "followUp/";
        samples = 0;
        agreement = 0;
    }

    void compare(List<RagEvidence> vector, List<RagEvidence> keyword) {
        var dense = vector.stream().limit(5).map(e -> ((RagEvidence.Vector) e).hit().chunkId()).toList();
        agreement += keyword.stream().limit(5).filter(e ->
                dense.contains(((RagEvidence.Vector) e).hit().chunkId())).count() / 5.0;
        samples++;
    }

    double agreement() { return samples == 0 ? 0 : agreement / samples; }

    public RetrievalDiagnostics() {
        this(null);
    }

    public RetrievalDiagnostics(Integer candidateBudget) {
        if (candidateBudget != null && (candidateBudget < 1 || candidateBudget > 600)) {
            throw new com.documind.foundation.exceptions.ClientException("回放候选预算须在 1 到 600 之间");
        }
        this.candidateBudget = candidateBudget;
    }

    int admitted(int size) {
        return candidateBudget == null ? size : Math.min(size, candidateBudget);
    }

    public record Candidate(
            String kbId,
            String docId,
            String chunkId,
            String channel,
            List<String> matched,
            List<String> context,
            List<Map<String, Object>> locations) {}

    private final List<RetrievalPatchService.Position> positions = new ArrayList<>();

    public List<RetrievalPatchService.Position> positions() {
        return positions;
    }

    void resolve(RetrievalPatchService feedback) {
        if (!capture) return;
        positions.clear();
        var ids = new LinkedHashMap<String, Set<String>>();
        for (var stage : stages.values()) {
            for (var c : stage) {
                var chunks = ids.computeIfAbsent(c.kbId(), k -> new LinkedHashSet<>());
                chunks.add(c.chunkId());
                chunks.addAll(c.matched());
                chunks.addAll(c.context());
            }
        }
        ids.forEach((kb, chunks) -> positions.addAll(feedback.positions(kb, List.copyOf(chunks))));
    }

    private final Map<String, List<Candidate>> stages = new LinkedHashMap<>();

    public Map<String, List<Candidate>> stages() {
        return stages;
    }

    void record(String name, List<RagEvidence> items) {
        if (!capture) return;
        String key = prefix + name;
        for (int i = 2; stages.containsKey(key); i++) key = prefix + name + "/" + i;
        stages.put(
                key,
                items.stream()
                        .map(
                                e -> {
                                    var h = ((RagEvidence.Vector) e).hit();
                                    return new Candidate(
                                            h.kbId(),
                                            h.docId(),
                                            h.chunkId(),
                                            h.sourceType(),
                                            h.matchedChunkIds(),
                                            h.contextChunkIds(),
                                            h.sourceLocators());
                                })
                        .toList());
    }
}
