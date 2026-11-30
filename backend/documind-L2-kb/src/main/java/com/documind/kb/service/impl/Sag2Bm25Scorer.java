package com.documind.kb.service.impl;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Field-weighted BM25F scorer aligned with SAG2 ({@code title: 2, heading: 2, body: 1}).
 *
 * <p>Uses collection-wide document frequencies when available, and gracefully falls back to
 * candidate-pool DF when corpus statistics are absent (for example, in isolated unit tests).
 */
public final class Sag2Bm25Scorer {
    static final double TITLE_WEIGHT = 2.0;
    static final double HEADING_WEIGHT = 2.0;
    static final double BODY_WEIGHT = 1.0;
    static final double K1 = 1.2;
    static final double B = 0.75;

    private Sag2Bm25Scorer() {}

    public record Candidate<T>(
            T payload, String title, String heading, String body, double lexicalHint) {}

    public record Scored<T>(T payload, double score) {}

    public static <T> List<Scored<T>> rank(
            String question,
            List<Candidate<T>> candidates,
            long totalDocs,
            Map<String, Long> docFrequencies) {
        return rank(question, Map.of(), candidates, totalDocs, docFrequencies);
    }

    public static <T> List<Scored<T>> rank(
            String question,
            Map<String, Double> extraTermWeights,
            List<Candidate<T>> candidates,
            long totalDocs,
            Map<String, Long> docFrequencies) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        var termWeights = new java.util.LinkedHashMap<String, Double>();
        for (String term : Sag2LexicalTokenizer.tokenizeQuery(question)) {
            termWeights.put(term, 1.0);
        }
        if (extraTermWeights != null && !extraTermWeights.isEmpty()) {
            for (var entry : extraTermWeights.entrySet()) {
                double weight = entry.getValue() == null ? 0.0 : entry.getValue();
                if (weight <= 0.0 || entry.getKey() == null || entry.getKey().isBlank()) {
                    continue;
                }
                for (String token : Sag2LexicalTokenizer.tokenizeQuery(entry.getKey())) {
                    termWeights.merge(token, weight, Math::max);
                }
            }
        }
        if (termWeights.isEmpty()) {
            return candidates.stream()
                    .map(c -> new Scored<>(c.payload(), c.lexicalHint()))
                    .toList();
        }
        List<String> queryTerms = List.copyOf(termWeights.keySet());

        int n = candidates.size();
        var termFreqs = new ArrayList<Map<String, Double>>(n);
        var fallbackDf = new HashMap<String, Long>();
        double[] docLengths = new double[n];
        double totalLength = 0.0;

        for (int i = 0; i < n; i++) {
            Candidate<T> candidate = candidates.get(i);
            var tf = new HashMap<String, Double>();
            var seenInDoc = new HashSet<String>();
            double length = 0.0;
            length += accumulate(candidate.title(), TITLE_WEIGHT, tf, seenInDoc);
            length += accumulate(candidate.heading(), HEADING_WEIGHT, tf, seenInDoc);
            length += accumulate(candidate.body(), BODY_WEIGHT, tf, seenInDoc);
            termFreqs.add(tf);
            docLengths[i] = length;
            totalLength += length;
            for (String term : seenInDoc) {
                fallbackDf.merge(term, 1L, Long::sum);
            }
        }

        double avgdl = Math.max(1.0, totalLength / n);
        boolean useGlobalStats = totalDocs > 0 && docFrequencies != null && !docFrequencies.isEmpty();
        double corpusN = useGlobalStats ? Math.max(totalDocs, n) : n;

        var idfs = new HashMap<String, Double>(queryTerms.size());
        for (String term : queryTerms) {
            long df =
                    useGlobalStats
                            ? docFrequencies.getOrDefault(term, fallbackDf.getOrDefault(term, 0L))
                            : fallbackDf.getOrDefault(term, 0L);
            double clampedDf = Math.min(Math.max(0.0, (double) df), corpusN);
            double idf = Math.log(1.0 + (corpusN - clampedDf + 0.5) / (clampedDf + 0.5));
            idfs.put(term, idf);
        }

        record Entry<T>(T payload, double score, double lexicalHint, int originalIndex) {}

        var entries = new ArrayList<Entry<T>>(n);
        for (int i = 0; i < n; i++) {
            Map<String, Double> tf = termFreqs.get(i);
            double dl = docLengths[i];
            double norm = K1 * (1.0 - B + B * (dl / avgdl));
            double score = 0.0;
            for (String term : queryTerms) {
                double weightedTf = tf.getOrDefault(term, 0.0);
                if (weightedTf <= 0.0) {
                    continue;
                }
                double queryWeight = termWeights.getOrDefault(term, 1.0);
                score +=
                        queryWeight
                                * idfs.get(term)
                                * ((weightedTf * (K1 + 1.0)) / (weightedTf + norm));
            }
            entries.add(new Entry<>(candidates.get(i).payload(), score, candidates.get(i).lexicalHint(), i));
        }

        entries.sort(
                Comparator.comparingDouble((Entry<T> e) -> e.score())
                        .reversed()
                        .thenComparing(
                                Comparator.comparingDouble((Entry<T> e) -> e.lexicalHint())
                                        .reversed())
                        .thenComparingInt(Entry::originalIndex));

        return entries.stream()
                .map(e -> new Scored<>(e.payload(), e.score() > 0.0 ? e.score() : e.lexicalHint()))
                .toList();
    }

    private static double accumulate(
            String text, double weight, Map<String, Double> tf, HashSet<String> seenInDoc) {
        List<String> tokens = Sag2LexicalTokenizer.tokenize(text);
        for (String token : tokens) {
            tf.merge(token, weight, Double::sum);
            seenInDoc.add(token);
        }
        return tokens.size() * weight;
    }
}
