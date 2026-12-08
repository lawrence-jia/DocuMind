package com.documind.rag.retrieval;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

/**
 * Port of WeKnora's Maximal Marginal Relevance selector ({@code internal/reranking/mmr.go}).
 *
 * <p>Greedily picks up to {@code k} candidates maximizing
 * {@code lambda * score - (1 - lambda) * maxJaccardRedundancy(candidate, selected)}.
 */
public final class WeKnoraMmrSelector {
    public static final double DEFAULT_LAMBDA = 0.7;

    private WeKnoraMmrSelector() {}

    public static <T> List<T> select(
            List<T> items,
            ToDoubleFunction<T> scoreExtractor,
            Function<T, String> textExtractor,
            int k,
            double lambda) {
        return select(items, scoreExtractor, textExtractor, k, lambda, false);
    }

    public static <T> List<T> select(
            List<T> items,
            ToDoubleFunction<T> scoreExtractor,
            Function<T, String> textExtractor,
            int k,
            double lambda,
            boolean pinFirst) {
        if (items == null || items.isEmpty() || k <= 0) {
            return List.of();
        }
        int limit = Math.min(k, items.size());
        if (limit == 1) {
            if (pinFirst) {
                return List.of(items.get(0));
            }
            int best = 0;
            double bestScore = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < items.size(); i++) {
                double score = lambda * scoreExtractor.applyAsDouble(items.get(i));
                if (score > bestScore) {
                    bestScore = score;
                    best = i;
                }
            }
            return List.of(items.get(best));
        }

        int n = items.size();
        var tokenSets = new ArrayList<Set<String>>(n);
        var scores = new double[n];
        var remaining = new ArrayList<Integer>(n);
        for (int i = 0; i < n; i++) {
            T item = items.get(i);
            scores[i] = scoreExtractor.applyAsDouble(item);
            tokenSets.add(tokenizeSimple(textExtractor.apply(item)));
            remaining.add(i);
        }

        var maxRedundancy = new double[n];
        var selected = new ArrayList<T>(limit);

        while (selected.size() < limit && !remaining.isEmpty()) {
            int bestPos = 0;
            if (!(pinFirst && selected.isEmpty())) {
                double bestMmr = Double.NEGATIVE_INFINITY;
                for (int pos = 0; pos < remaining.size(); pos++) {
                    int idx = remaining.get(pos);
                    double mmr = lambda * scores[idx] - (1.0 - lambda) * maxRedundancy[idx];
                    if (mmr > bestMmr) {
                        bestMmr = mmr;
                        bestPos = pos;
                    }
                }
            }
            int chosen = remaining.remove(bestPos);
            selected.add(items.get(chosen));
            if (selected.size() == limit || remaining.isEmpty()) {
                break;
            }
            Set<String> chosenTokens = tokenSets.get(chosen);
            if (chosenTokens.isEmpty()) {
                continue;
            }
            for (int idx : remaining) {
                double sim = jaccard(tokenSets.get(idx), chosenTokens);
                if (sim > maxRedundancy[idx]) {
                    maxRedundancy[idx] = sim;
                }
            }
        }
        return List.copyOf(selected);
    }

    private static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0.0;
        }
        Set<String> smaller = a.size() <= b.size() ? a : b;
        Set<String> larger = a.size() <= b.size() ? b : a;
        int intersection = 0;
        for (String token : smaller) {
            if (larger.contains(token)) {
                intersection++;
            }
        }
        if (intersection == 0) {
            return 0.0;
        }
        int union = a.size() + b.size() - intersection;
        return (double) intersection / union;
    }

    static Set<String> tokenizeSimple(String text) {
        if (text == null || text.isBlank()) {
            return Set.of();
        }
        var tokens = new HashSet<String>();
        var latin = new StringBuilder();
        var hanRun = new ArrayList<Integer>();

        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
                flushLatin(latin, tokens);
                hanRun.add(cp);
            } else if (Character.isLetterOrDigit(cp)) {
                flushHan(hanRun, tokens);
                latin.appendCodePoint(Character.toLowerCase(cp));
            } else {
                flushLatin(latin, tokens);
                flushHan(hanRun, tokens);
            }
        }
        flushLatin(latin, tokens);
        flushHan(hanRun, tokens);
        return tokens;
    }

    private static void flushLatin(StringBuilder latin, Set<String> tokens) {
        if (latin.length() > 0) {
            tokens.add(latin.toString().toLowerCase(Locale.ROOT));
            latin.setLength(0);
        }
    }

    private static void flushHan(List<Integer> hanRun, Set<String> tokens) {
        int len = hanRun.size();
        if (len == 0) {
            return;
        }
        if (len == 1) {
            tokens.add(new String(Character.toChars(hanRun.get(0))));
        } else {
            // CJK bigrams capture phrase overlap cleanly without requiring an external tokenizer.
            for (int i = 0; i < len - 1; i++) {
                tokens.add(
                        new String(Character.toChars(hanRun.get(i)))
                                + new String(Character.toChars(hanRun.get(i + 1))));
            }
        }
        hanRun.clear();
    }
}
