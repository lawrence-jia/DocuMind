package com.documind.rag.retrieval;

import com.documind.kb.service.RetrievalPatchService;
import com.documind.rag.prompt.EvidenceSnapshot;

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

    public record Round(String action, List<String> queries, String ranking, String quality,
                        List<String> added, List<String> dropped, List<String> selected, List<String> read,
                        List<String> missing, List<String> stages, String assessment, boolean degraded,
                        String snapshotId, List<String> rendered) {}

    private final List<Round> rounds = new ArrayList<>();
    private List<String> previous = List.of();
    private String stopReason = "";
    private String ranking = "";
    private List<String> missing = List.of();
    private final List<String> stageKeys = new ArrayList<>();
    private boolean degraded;
    private String assessment = "";

    private String snapshotId = "";
    private List<String> rendered = List.of();

    void snapshot(EvidenceSnapshot snapshot) {
        if (!capture) return;
        snapshotId = snapshot.id();
        rendered = snapshot.citations().stream().map(c -> c.kbId() + "/" + c.chunkId() + "@"
                + c.publishedParseVersion() + ":" + c.snippet().codePointCount(0, c.snippet().length())).toList();
    }

    void assessment(String value) { assessment = value; }

    void missing(List<String> aspects) { missing = aspects; }
    void finalSelection(List<RagEvidence> evidence) {
        if (!capture) return;
        stages.remove(prefix + "selected");
        record("selected", evidence);
    }

    public List<Round> rounds() { return List.copyOf(rounds); }
    public String stopReason() { return stopReason; }
    void stop(String reason) { stopReason = reason; }
    void degraded() { degraded = true; }
    boolean isDegraded() { return degraded; }
    void ranking(String method) { ranking = method; }

    void round(String action, List<String> queries, String quality, List<RagEvidence> selected, List<RagEvidence> read) {
        var ids = ids(selected);
        var added = ids.stream().filter(id -> !previous.contains(id)).toList();
        var dropped = previous.stream().filter(id -> !ids.contains(id)).toList();
        rounds.add(new Round(action, List.copyOf(queries), ranking, quality, added, dropped, ids, ids(read),
                missing, List.copyOf(stageKeys), assessment, degraded, snapshotId, rendered));
        stageKeys.clear();
        assessment = "";
        degraded = false;
        missing = List.of();
        previous = ids;
        ranking = "";
    }

    private List<String> ids(List<RagEvidence> items) {
        return items.stream().map(item -> {
            var hit = ((RagEvidence.Vector) item).hit();
            return hit.kbId() + "/" + hit.chunkId() + "@" + hit.publishedParseVersion();
        }).toList();
    }

    void begin(boolean followUp) {
        prefix = followUp ? "followUp/" : "";
        degraded = false;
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

    boolean capturing() { return capture; }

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
        // Keep the last selection at the stable keys consumed by evaluation clients.
        if ("selected".equals(name) && stages.containsKey(key)) {
            int index = 1;
            while (stages.containsKey(key + "/" + index)) index++;
            stages.put(key + "/" + index, stages.remove(key));
        }
        for (int i = 2; stages.containsKey(key); i++) key = prefix + name + "/" + i;
        if (!"selected".equals(name)) stageKeys.add(key);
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
