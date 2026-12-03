package com.documind.console.controller;

import cn.dev33.satoken.stp.StpUtil;

import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.RetrievalPatchService;
import com.documind.kb.service.RetrievalPatchService.Kind;
import com.documind.kb.service.RetrievalPatchService.Position;
import com.documind.rag.prompt.RagCitation;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.retrieval.RetrievalDiagnostics;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.rag.service.RetrievalMemoryService;

import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/rag/retrieval-feedback/{kb}")
@RequiredArgsConstructor
public class RetrievalFeedbackController {
    private final RetrievalPatchService patches;
    private final RagRetrievalService retrieval;
    private final RagPromptBuilder prompts;
    private final EmbeddingService embeddings;
    private final RetrievalMemoryService memory;
    @Value("${documind.benchmark.as-of:false}")
    private boolean benchmarkAsOf;

    @PostMapping("/learn")
    public Result<RetrievalMemoryService.Outcome> learn(
            @PathVariable String kb, @RequestBody RetrievalMemoryService.Sample sample) {
        StpUtil.checkRole("admin");
        return Results.success(memory.learn(kb, sample));
    }

    @PostMapping("/proposals/{id}/embedding")
    public Result<Void> embedInterval(@PathVariable String kb, @PathVariable String id) {
        StpUtil.checkRole("admin");
        var input = patches.embeddingInput(kb, id);
        var vector = embeddings.embed(input.text(), input.model());
        patches.saveEmbedding(kb, id, input, vector);
        return Results.success();
    }

    @PostMapping("/proposals")
    public Result<String> propose(
            @PathVariable String kb, @RequestBody RetrievalPatchService.Proposal proposal) {
        StpUtil.checkRole("admin");
        return Results.success(patches.propose(kb, proposal));
    }

    @PutMapping("/proposals/{id}")
    public Result<Void> publish(
            @PathVariable String kb, @PathVariable String id, @RequestParam boolean active) {
        StpUtil.checkRole("admin");
        patches.publish(kb, id, active);
        return Results.success();
    }

    public record Replay(
            String question,
            List<String> queries,
            List<Kind> kinds,
            String draft,
            Integer topK,
            Integer candidateBudget,
            OffsetDateTime evaluationAsOf) {
        public Replay(
                String question,
                List<String> queries,
                List<Kind> kinds,
                String draft,
                Integer topK,
                Integer candidateBudget) {
            this(question, queries, kinds, draft, topK, candidateBudget, null);
        }
    }

    public record ReplayResult(
            Map<String, List<RetrievalDiagnostics.Candidate>> stages,
            List<RagCitation> sent,
            List<Position> positions) {}

    /**
     * Runs the production retrieval and prompt budget with controlled queries, without generation.
     */
    @PostMapping("/replay")
    public Result<ReplayResult> replay(@PathVariable String kb, @RequestBody Replay replay) {
        StpUtil.checkRole("admin");
        if (replay.question() == null
                || replay.question().isBlank()
                || replay.question().length() > 4000) throw new ClientException("请输入回放问题");
        var queries = replay.queries() == null ? List.of(replay.question()) : replay.queries();
        var kinds = replay.kinds() == null ? List.<Kind>of() : replay.kinds();
        var target =
                new RagRetrievalService.Target(
                        kb, queries, replay.topK() == null ? 0 : replay.topK());
        var diagnostics = new RetrievalDiagnostics(replay.candidateBudget());
        var result =
                retrieval.retrieveRouted(
                        List.of(target), () -> false, kinds, replay.draft(), diagnostics,
                        benchmarkAsOf ? replay.evaluationAsOf() : null);
        var sent =
                result.isEmpty()
                        ? List.<RagCitation>of()
                        : prompts.build(replay.question(), result, null, List.of(), null)
                                .citations();
        return Results.success(
                new ReplayResult(diagnostics.stages(), sent, diagnostics.positions()));
    }
}
