package com.documind.rag.retrieval;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.RetrievalPatchService.Kind;
import com.documind.kb.service.impl.Sag2LexicalTokenizer;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.RagPreparedPrompt;
import com.documind.rag.prompt.RagCitation;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.service.QueryRewriteService;
import com.documind.rag.service.QueryRewriteService.QueryIntent;
import com.documind.rag.service.QueryTermNormalizer;
import com.documind.repository.chat.*;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.repository.rerank.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/** One policy for live questions and administrative replay. No answer generation or history writes. */
@Service
@RequiredArgsConstructor
@Slf4j
public class RetrievalPipeline {
    private final RagRetrievalService retrieval;
    private final QueryTermNormalizer terms;
    private final QueryRewriteService rewrite;
    private final RagPromptBuilder prompts;
    private final JevDecisionClient judge;
    private final ResourceLimiter limits;
    private final ChatClient client;
    private final AiModelProperties models;
    private final RagChatProperties config;

    public record Control(BooleanSupplier cancelled, AtomicReference<ChatClient.Call> active) {
        public static Control replay() {
            return new Control(Thread.currentThread()::isInterrupted, new AtomicReference<>());
        }

        public void check() {
            if (cancelled.getAsBoolean()) throw new CancellationException("任务已结束");
        }
    }

    public record Plan(String question, QueryIntent intent, List<String> queries, boolean fixed) {
        public static Plan fixed(String question, List<String> queries) {
            return new Plan(question, QueryIntent.KB_SEARCH, queries, true);
        }
    }
    public record Options(List<Kind> kinds, String draft, int topK, OffsetDateTime asOf) {}
    public enum Quality { EMPTY, PARTIAL, SUFFICIENT, UNCHECKED }
    public record Result(List<RagEvidence> evidence, Quality quality, List<String> followUp) {}

    public Plan plan(String question, List<ChatMessage> turns, boolean attachment, Control control) {
        control.check();
        String normalized = question;
        try { normalized = terms.normalize(question); }
        catch (RuntimeException unavailable) { log.warn("Term normalization unavailable"); }
        String model = models.getChat().getDefaultModel();
        if (!config.isIntentRoutingEnabled()) {
            if (config.isQueryRewriteEnabled() && !turns.isEmpty()
                    && !Boolean.FALSE.equals(decide(JevTaskType.CONTEXT_DEPENDENCY, normalized,
                    turns.stream().map(m -> m.role() + " " + m.content()).toList()))) {
                normalized = rewrite.standalone(normalized, turns, model, request -> invoke(request, control));
            }
            return new Plan(normalized, QueryIntent.KB_SEARCH, List.of(normalized), false);
        }
        var parsed = rewrite.understand(normalized, turns, attachment, model, request -> invoke(request, control));
        if (parsed == null || parsed.queries() == null || parsed.queries().isEmpty())
            return new Plan(normalized, QueryIntent.KB_SEARCH, List.of(normalized), false);
        var intent = parsed.intent();
        if (intent == null || (intent == QueryIntent.ATTACHMENT_ONLY && !attachment)
                || (intent == QueryIntent.SUMMARIZE && turns.isEmpty())) intent = QueryIntent.KB_SEARCH;
        return new Plan(question, intent, parsed.queries(), false);
    }

    public Result search(Plan plan, List<String> ids, Options options, RetrievalDiagnostics diagnostics, Control control) {
        control.check();
        if (plan.intent() != QueryIntent.KB_SEARCH) return new Result(List.of(), Quality.EMPTY, List.of());
        int topK = options.topK() > 0 ? Math.min(options.topK(), 100) : config.getTopK();
        var asOf = options.asOf() == null ? OffsetDateTime.now(ZoneOffset.UTC) : options.asOf();
        var kinds = options.kinds() == null ? config.getFeedbackKinds() : options.kinds();
        var targets = ids.stream().distinct().map(id -> new RagRetrievalService.Target(id, plan.queries(), options.topK())).toList();
        var evidence = retrieval.retrieveRouted(targets, control.cancelled(), kinds, options.draft(), diagnostics, asOf);
        control.check();
        // Explicit queries freeze the input for patch comparisons. Never generate extra search terms.
        if (plan.fixed()) return new Result(evidence, evidence.isEmpty() ? Quality.EMPTY : Quality.UNCHECKED, List.of());
        var quality = assess(plan.question(), evidence, diagnostics);
        var extra = List.<String>of();
        if (config.isFollowUpEnabled() && judge.isEnabled() && (quality == Quality.EMPTY || quality == Quality.PARTIAL)) {
            double pressure = Math.max(Math.max(limits.chat.pressure(), limits.jev.pressure()),
                    Math.max(limits.database.pressure(), limits.embedding.pressure()));
            if (pressure < .85) {
                extra = gaps(plan, evidence, control, pressure < .6 ? 3 : 1);
                if (!extra.isEmpty()) {
                    control.check();
                    var queries = extra;
                    var followUp = ids.stream().distinct().map(id -> new RagRetrievalService.Target(id, queries, topK)).toList();
                    diagnostics.beginFollowUp();
                    evidence = retrieval.retrieveRouted(followUp, control.cancelled(), kinds, options.draft(),
                            diagnostics, asOf, evidence, plan.question());
                    quality = assess(plan.question(), evidence, diagnostics);
                }
            }
        }
        control.check();
        return new Result(evidence.stream().limit(topK).toList(), quality, extra);
    }

    public List<RagCitation> citations(Plan plan, Result result) {
        return usable(result) ? prepare(plan, result, null, List.of(), null).citations() : List.of();
    }

    public boolean usable(Result result) {
        return !result.evidence().isEmpty() && (result.quality() != Quality.PARTIAL
                || config.getGroundingMode() != RagChatProperties.GroundingMode.STRICT);
    }

    public RagPreparedPrompt prepare(Plan plan, Result result, String summary, List<ChatMessage> history, String attachments) {
        return prompts.build(plan.question(), result.evidence(), summary, history, attachments);
    }

    private Quality assess(String question, List<RagEvidence> evidence, RetrievalDiagnostics diagnostics) {
        if (evidence.isEmpty()) return Quality.EMPTY;
        if (!judge.isEnabled()) return Quality.UNCHECKED;
        if (config.isStatisticalPassEnabled() && diagnostics.agreement() >= config.getFastAgreement()) {
            var tokens = Sag2LexicalTokenizer.tokenizeQuery(question);
            var text = evidence.stream().map(RagEvidence::content).collect(Collectors.joining("\n")).toLowerCase(Locale.ROOT);
            double coverage = tokens.isEmpty() ? 0 : tokens.stream().filter(text::contains).count() / (double) tokens.size();
            double similarity = evidence.stream().map(item -> ((RagEvidence.Vector) item).hit().distance())
                    .filter(Objects::nonNull).mapToDouble(d -> 1 - d).max().orElse(-1);
            if (similarity >= config.getFastSimilarity() && coverage >= config.getFastCoverage()) return Quality.SUFFICIENT;
        }
        Boolean enough = decide(JevTaskType.EVIDENCE_SUFFICIENCY, question, snippets(question, evidence, 1800));
        return enough == null ? Quality.UNCHECKED : enough ? Quality.SUFFICIENT : Quality.PARTIAL;
    }

    private Boolean decide(JevTaskType task, String question, List<String> context) {
        if (!judge.isEnabled()) return null;
        try { return judge.decide(task, question, context); }
        catch (CancellationException cancelled) { throw cancelled; }
        catch (RuntimeException unavailable) { log.warn("JEV {} unavailable", task); return null; }
    }

    private List<String> gaps(Plan plan, List<RagEvidence> evidence, Control control, int budget) {
        try {
            return rewrite.fillGaps(plan.question(), snippets(plan.question(), evidence, 480),
                            models.getChat().getDefaultModel(), request -> invoke(request, control)).stream()
                    .filter(q -> !plan.queries().contains(q)).distinct().limit(Math.min(budget, config.getMaxSearchQuestions())).toList();
        } catch (CancellationException cancelled) { throw cancelled; }
        catch (RuntimeException unavailable) { log.warn("Supplemental query unavailable"); return List.of(); }
    }

    private List<String> snippets(String question, List<RagEvidence> evidence, int chars) {
        return evidence.stream().limit(10).map(e -> e.docName() + "\n" +
                RagPromptBuilder.extractRelevantSnippet(question, e.content(), chars)).toList();
    }

    private String invoke(ChatRequest request, Control control) {
        return limits.chat.call(() -> {
            control.check();
            var call = client.newCall(request);
            control.active().set(call);
            var text = new StringBuilder();
            try {
                control.check();
                call.execute(delta -> {
                    control.check();
                    if (text.length() + delta.length() > 12000) throw new ClientException("中间模型输出过长");
                    text.append(delta);
                });
                control.check();
                return text.toString();
            } catch (RuntimeException failure) {
                call.cancel();
                throw failure;
            } finally { control.active().compareAndSet(call, null); }
        });
    }
}
