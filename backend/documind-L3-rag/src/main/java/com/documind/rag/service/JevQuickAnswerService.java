package com.documind.rag.service;

import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.EvidenceSnapshot;
import com.documind.rag.prompt.RagCitation;
import com.documind.repository.rerank.JevDecisionClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Conservative quick-answer path. The host prepares finite excerpts, JEV selects an ID, and the
 * host returns the selected source text. JEV never writes user-visible answer text.
 */
@Component
@RequiredArgsConstructor
public class JevQuickAnswerService {
    private static final Pattern COMPLEX = Pattern.compile(
            "(?is).*(对比|区别|分别|比较|总结|以及|和|哪些|为什么|如何|步骤|列出|多跳|compare|difference|why|how|which|list|summarize| and | or ).*");
    private static final Pattern SENTENCE = Pattern.compile("(?<=[。！？!?；;\\.])\\s*");
    private static final Pattern TOKEN = Pattern.compile("[\\p{IsHan}]{2,}|[A-Za-z][A-Za-z0-9_-]{1,}");

    private final JevDecisionClient jev;
    private final RagChatProperties properties;

    public record Result(boolean attempted, String reason, String text, RagCitation citation, double confidence) {
        static Result skipped(String reason) { return new Result(false, reason, null, null, 0); }
        static Result unavailable(String reason) { return new Result(true, reason, null, null, 0); }
        static Result selected(String text, RagCitation citation, double confidence) {
            return new Result(true, "SELECTED", text, citation, confidence);
        }
        public boolean selected() { return text != null && citation != null; }
    }

    public Result select(String question, EvidenceSnapshot snapshot, boolean sufficient,
                        boolean hasHistory, boolean hasSummary, boolean hasAttachment) {
        if (!properties.isJevQuickAnswerEnabled()) return Result.skipped("DISABLED");
        if (!sufficient || snapshot == null || snapshot.truncated()) return Result.skipped("EVIDENCE_NOT_READY");
        if (hasHistory || hasSummary || hasAttachment) return Result.skipped("BACKGROUND_PRESENT");
        if (question == null || question.isBlank()) return Result.skipped("EMPTY_QUESTION");
        if (properties.isJevQuickAnswerSimpleOnly() && COMPLEX.matcher(question).matches()) {
            return Result.skipped("COMPLEX_QUESTION");
        }
        if (jev == null || !jev.supportsChoice()) return Result.skipped("JEV_CHOICE_UNAVAILABLE");
        List<RagCitation> allCitations = snapshot.citations();
        if (allCitations.isEmpty()) {
            return Result.skipped("CANDIDATE_COUNT");
        }
        int candidateLimit = Math.max(1, properties.getJevQuickAnswerMaxCandidates());
        List<RagCitation> citations = allCitations.size() <= candidateLimit
                ? allCitations
                : List.copyOf(allCitations.subList(0, candidateLimit));
        List<JevDecisionClient.Candidate> candidates = new ArrayList<>(citations.size());
        for (int i = 0; i < citations.size(); i++) {
            String text = excerpt(question, citations.get(i).snippet(), properties.getJevQuickAnswerMaxChars());
            if (text.isBlank()) return Result.skipped("EMPTY_CANDIDATE");
            candidates.add(new JevDecisionClient.Candidate("candidate_" + (i + 1), text));
        }
        Optional<JevDecisionClient.Choice> choice = jev.choose(question, candidates);
        if (choice.isEmpty()) return Result.unavailable("JEV_NO_SELECTION");
        int index;
        try {
            index = Integer.parseInt(choice.get().id().substring("candidate_".length())) - 1;
        } catch (RuntimeException malformed) {
            return Result.unavailable("JEV_BAD_SELECTION");
        }
        if (index < 0 || index >= citations.size()) return Result.unavailable("JEV_BAD_SELECTION");
        RagCitation citation = citations.get(index);
        String text = excerpt(question, citation.snippet(), properties.getJevQuickAnswerMaxChars())
                + "\n\n[来源" + citation.index() + "]";
        return Result.selected(text, citation, choice.get().confidence());
    }

    private String excerpt(String question, String source, int maxChars) {
        if (source == null || source.isBlank()) return "";
        int limit = Math.max(64, maxChars);
        if (source.codePointCount(0, source.length()) <= limit) return source.trim();
        String best = null;
        int bestScore = -1;
        for (String sentence : SENTENCE.split(source)) {
            String candidate = sentence.trim();
            if (candidate.isEmpty()) continue;
            int score = 0;
            var matcher = TOKEN.matcher(question == null ? "" : question);
            while (matcher.find()) {
                String token = matcher.group();
                if (candidate.toLowerCase().contains(token.toLowerCase())) score++;
            }
            if (score > bestScore) {
                best = candidate;
                bestScore = score;
            }
        }
        String selected = best == null ? source.trim() : best;
        if (selected.codePointCount(0, selected.length()) <= limit) return selected;
        return selected.substring(0, selected.offsetByCodePoints(0, limit)).trim();
    }
}
