package com.documind.rag.controller;

import cn.dev33.satoken.stp.StpUtil;

import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.RetrievalPatchService;
import com.documind.kb.service.RetrievalPatchService.Kind;
import com.documind.kb.service.RetrievalPatchService.Position;
import com.documind.rag.prompt.RagCitation;
import com.documind.rag.retrieval.RetrievalPipeline;
import com.documind.rag.service.QueryRewriteService.QueryIntent;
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
    private final RetrievalPipeline pipeline;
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
            List<Position> positions, QueryIntent intent, List<String> queries,
            RetrievalPipeline.Quality quality, List<String> followUp,
            List<RetrievalDiagnostics.Round> rounds, String stopReason) {}

    /**
     * Runs the production retrieval and prompt budget with controlled queries, without generation.
     */
    @PostMapping("/replay")
    public Result<ReplayResult> replay(@PathVariable String kb, @RequestBody Replay replay) {
        StpUtil.checkRole("admin");
        if (replay.question() == null
                || replay.question().isBlank()
                || replay.question().length() > 4000) throw new ClientException("请输入回放问题");
        var control = RetrievalPipeline.Control.replay();
        var diagnostics = new RetrievalDiagnostics(replay.candidateBudget());
        var plan = replay.queries() == null
                ? pipeline.plan(replay.question(), List.of(), false, control)
                : RetrievalPipeline.Plan.fixed(replay.question(), replay.queries());
        var options = new RetrievalPipeline.Options(replay.kinds(), replay.draft(),
                replay.topK() == null ? 0 : replay.topK(), benchmarkAsOf ? replay.evaluationAsOf() : null, null);
        var result = pipeline.search(plan, List.of(kb), options, diagnostics, control);
        var sent = pipeline.citations(result);
        return Results.success(new ReplayResult(diagnostics.stages(), sent, diagnostics.positions(),
                plan.intent(), plan.queries(), result.quality(), result.followUp(), diagnostics.rounds(), diagnostics.stopReason()));
    }
}
