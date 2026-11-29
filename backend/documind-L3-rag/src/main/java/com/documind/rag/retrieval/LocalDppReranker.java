package com.documind.rag.retrieval;

import com.documind.kb.service.impl.Sag2LexicalTokenizer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Zero-model local Determinantal Point Process (DPP) diversity reranker ported from SAG2.
 *
 * <p>Builds a TF-IDF cosine kernel weighted by rank-derived quality scores and runs greedy Cholesky
 * selection. Distinct candidates keep their exact original order, while near-duplicate chunks are
 * pushed down so complementary evidence enters Top-K.
 */
public final class LocalDppReranker {
    private LocalDppReranker() {}

    public static <T> List<T> rank(
            List<T> candidates, java.util.function.Function<T, String> textExtractor, int topK) {
        if (candidates == null || candidates.size() < 2 || topK <= 0) {
            return candidates == null ? List.of() : List.copyOf(candidates);
        }
        int window = Math.min(candidates.size(), Math.max(topK * 2, 10));
        List<T> head = candidates.subList(0, window);
        int n = head.size();

        var tokenCounts = new ArrayList<Map<String, Integer>>(n);
        var docFreq = new HashMap<String, Integer>();
        for (T item : head) {
            var counts = new HashMap<String, Integer>();
            var seen = new HashSet<String>();
            for (String token : Sag2LexicalTokenizer.tokenize(textExtractor.apply(item))) {
                counts.merge(token, 1, Integer::sum);
                seen.add(token);
            }
            tokenCounts.add(counts);
            for (String term : seen) {
                docFreq.merge(term, 1, Integer::sum);
            }
        }

        var vectors = new ArrayList<Map<String, Double>>(n);
        for (int i = 0; i < n; i++) {
            var vec = new HashMap<String, Double>();
            double normSq = 0.0;
            for (var entry : tokenCounts.get(i).entrySet()) {
                double idf = Math.log((1.0 + n) / (1.0 + docFreq.get(entry.getKey()))) + 1.0;
                double val = (1.0 + Math.log(entry.getValue())) * idf;
                vec.put(entry.getKey(), val);
                normSq += val * val;
            }
            if (normSq > 0.0) {
                double norm = Math.sqrt(normSq);
                vec.replaceAll((k, v) -> v / norm);
            }
            vectors.add(vec);
        }

        double[] scores = new double[n];
        for (int i = 0; i < n; i++) {
            scores[i] = 1.0 / (1.0 + 0.1 * i);
        }

        double[][] kernel = new double[n][n];
        double[] residuals = new double[n];
        double maxResidual = 0.0;
        for (int i = 0; i < n; i++) {
            residuals[i] = scores[i] * scores[i];
            kernel[i][i] = residuals[i];
            if (residuals[i] > maxResidual) {
                maxResidual = residuals[i];
            }
            for (int j = i + 1; j < n; j++) {
                double sim = cosine(vectors.get(i), vectors.get(j));
                double val = scores[i] * scores[j] * sim;
                kernel[i][j] = val;
                kernel[j][i] = val;
            }
        }

        double tolerance = n * Math.ulp(maxResidual);
        double[][] coeffs = new double[n][n];
        boolean[] picked = new boolean[n];
        var ordered = new ArrayList<T>(candidates.size());

        for (int step = 0; step < n; step++) {
            int winner = -1;
            double best = -1.0;
            for (int i = 0; i < n; i++) {
                if (!picked[i] && residuals[i] > best) {
                    best = residuals[i];
                    winner = i;
                }
            }
            if (winner < 0 || best <= tolerance) {
                for (int i = 0; i < n; i++) {
                    if (!picked[i]) {
                        ordered.add(head.get(i));
                    }
                }
                break;
            }
            picked[winner] = true;
            ordered.add(head.get(winner));
            double denom = Math.sqrt(residuals[winner]);
            for (int i = 0; i < n; i++) {
                if (picked[i]) {
                    continue;
                }
                double dot = 0.0;
                for (int s = 0; s < step; s++) {
                    dot += coeffs[winner][s] * coeffs[i][s];
                }
                double proj = (kernel[winner][i] - dot) / denom;
                coeffs[i][step] = proj;
                residuals[i] = Math.max(0.0, residuals[i] - proj * proj);
            }
        }

        if (window < candidates.size()) {
            ordered.addAll(candidates.subList(window, candidates.size()));
        }
        return List.copyOf(ordered);
    }

    private static double cosine(Map<String, Double> a, Map<String, Double> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0.0;
        }
        Map<String, Double> smaller = a.size() <= b.size() ? a : b;
        Map<String, Double> larger = smaller == a ? b : a;
        double sum = 0.0;
        for (var entry : smaller.entrySet()) {
            Double other = larger.get(entry.getKey());
            if (other != null) {
                sum += entry.getValue() * other;
            }
        }
        return sum;
    }
}
