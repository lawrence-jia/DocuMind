package com.documind.kb.service.impl;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-LLM bridge term extractor ported from SAG2's {@code expansion_terms}.
 *
 * <p>Scores candidate words and capitalized name phrases from high-scoring seed passages using:
 * {@code (1 + ln(tf)) * idf(t) * (1 + sentence_query_context_idf) * (0.5 + 0.5 * seedWeight)}.
 */
public final class Sag2ExpansionTermExtractor {
    private static final Pattern SENTENCE_SPLIT =
            Pattern.compile("(?<!\\b[A-Z])[.!?]\\s+|[。！？]+\\s*|\\n+");
    private static final Pattern NAME_PHRASE =
            Pattern.compile(
                    "(?<![\\p{L}\\p{N}])(?:\\p{Lu}\\.|\\p{Lu}[\\p{L}\\p{M}]*(?:[-’']\\p{Lu}[\\p{L}\\p{M}]*)*)"
                            + "(?:[ \\t]+(?:\\p{Lu}\\.|\\p{Lu}[\\p{L}\\p{M}]*(?:[-’']\\p{Lu}[\\p{L}\\p{M}]*)*))+"
                            + "(?![\\p{L}\\p{N}])");

    private Sag2ExpansionTermExtractor() {}

    public record Seed(String chunkId, String content, double score) {}

    public record TermScore(
            String term,
            double score,
            int termFrequency,
            long documentFrequency,
            double queryContextScore,
            boolean namePhrase) {}

    /** Collects all distinct candidate lexical terms from seeds so DF can be fetched in one batch. */
    public static List<String> collectCandidateTerms(String query, List<Seed> seeds) {
        if (seeds == null || seeds.isEmpty()) {
            return List.of();
        }
        var terms = new LinkedHashSet<String>();
        terms.addAll(Sag2LexicalTokenizer.tokenizeQuery(query));
        for (Seed seed : seeds) {
            if (seed == null || seed.content() == null || seed.content().isBlank()) {
                continue;
            }
            for (String sentence : SENTENCE_SPLIT.split(seed.content())) {
                terms.addAll(Sag2LexicalTokenizer.tokenize(sentence));
                Matcher matcher = NAME_PHRASE.matcher(sentence);
                while (matcher.find()) {
                    List<String> phraseTokens = Sag2LexicalTokenizer.tokenize(matcher.group());
                    if (!phraseTokens.isEmpty()) {
                        terms.add(String.join(" ", phraseTokens));
                        terms.addAll(phraseTokens);
                    }
                }
            }
        }
        return List.copyOf(terms);
    }

    public static List<TermScore> extract(
            String query,
            List<Seed> seeds,
            long totalDocs,
            Map<String, Long> docFrequencies,
            int limit) {
        if (seeds == null || seeds.isEmpty() || limit <= 0) {
            return List.of();
        }
        Set<String> originalTerms = new HashSet<>(Sag2LexicalTokenizer.tokenizeQuery(query));
        double maxScore = 0.0;
        for (Seed seed : seeds) {
            if (seed != null && Double.isFinite(seed.score()) && seed.score() > maxScore) {
                maxScore = seed.score();
            }
        }
        double effectiveTotal = Math.max(1.0, totalDocs > 0 ? totalDocs : seeds.size());
        Map<String, Long> dfMap = docFrequencies == null ? Map.of() : docFrequencies;

        var ranked = new HashMap<String, TermScore>();
        for (Seed seed : seeds) {
            if (seed == null || seed.content() == null || seed.content().isBlank()) {
                continue;
            }
            var sentenceEntries = new ArrayList<Map.Entry<String, List<String>>>();
            var phraseTerms = new HashSet<String>();
            for (String sentence : SENTENCE_SPLIT.split(seed.content())) {
                if (sentence.isBlank()) {
                    continue;
                }
                var ungrouped = new StringBuilder();
                var sentenceNames = new ArrayList<String>();
                Matcher matcher = NAME_PHRASE.matcher(sentence);
                int end = 0;
                while (matcher.find()) {
                    List<String> phraseTokens = Sag2LexicalTokenizer.tokenize(matcher.group());
                    if (!phraseTokens.isEmpty()) {
                        String phrase = String.join(" ", phraseTokens);
                        phraseTerms.add(phrase);
                        sentenceNames.add(phrase);
                    }
                    ungrouped.append(sentence, end, matcher.start()).append(' ');
                    end = matcher.end();
                }
                ungrouped.append(sentence, end, sentence.length());
                var words = new ArrayList<>(Sag2LexicalTokenizer.tokenize(ungrouped.toString()));
                words.addAll(sentenceNames);
                sentenceEntries.add(Map.entry(sentence, words));
            }

            var counts = new LinkedHashMap<String, Integer>();
            for (var entry : sentenceEntries) {
                for (String word : entry.getValue()) {
                    counts.merge(word, 1, Integer::sum);
                }
            }

            var contextScores = new HashMap<String, Double>();
            for (var entry : sentenceEntries) {
                double context = 0.0;
                var seenQueryTerms = new HashSet<String>();
                for (String token : Sag2LexicalTokenizer.tokenize(entry.getKey())) {
                    if (originalTerms.contains(token) && seenQueryTerms.add(token)) {
                        long freq = lookupDf(token, dfMap);
                        context += idf(effectiveTotal, freq);
                    }
                }
                for (String word : entry.getValue()) {
                    contextScores.merge(word, context, Math::max);
                }
            }

            double seedRatio = maxScore > 0.0 ? Math.max(0.0, seed.score()) / maxScore : 0.0;
            double seedWeight = 0.5 + 0.5 * seedRatio;

            for (var entry : counts.entrySet()) {
                String term = entry.getKey();
                int tf = entry.getValue();
                List<String> parts = Sag2LexicalTokenizer.tokenize(term);
                if (parts.isEmpty() || originalTerms.containsAll(parts)) {
                    continue;
                }
                long df = lookupDf(term, dfMap);
                if (df <= 0 && !dfMap.isEmpty()) {
                    // For multi-word name phrases absent from single-token DF, approximate with rarest component.
                    if (phraseTerms.contains(term)) {
                        long minPartDf = Long.MAX_VALUE;
                        for (String part : parts) {
                            long partDf = dfMap.getOrDefault(part, 0L);
                            if (partDf > 0 && partDf < minPartDf) {
                                minPartDf = partDf;
                            }
                        }
                        df = minPartDf == Long.MAX_VALUE ? 0L : minPartDf;
                    }
                    if (df <= 0) {
                        continue;
                    }
                }
                double termIdf = idf(effectiveTotal, Math.max(1L, df));
                double context = contextScores.getOrDefault(term, 0.0);
                double score = (1.0 + Math.log(tf)) * termIdf * (1.0 + context) * seedWeight;
                TermScore candidate =
                        new TermScore(
                                term, score, tf, df, context, phraseTerms.contains(term));
                ranked.merge(term, candidate, (a, b) -> b.score() > a.score() ? b : a);
            }
        }

        return ranked.values().stream()
                .sorted(
                        Comparator.comparingDouble(TermScore::score)
                                .reversed()
                                .thenComparing(TermScore::term))
                .limit(limit)
                .toList();
    }

    private static long lookupDf(String term, Map<String, Long> dfMap) {
        return dfMap.getOrDefault(term, 0L);
    }

    private static double idf(double totalDocs, long df) {
        double clamped = Math.min(Math.max(0.0, (double) df), totalDocs);
        return Math.log(1.0 + (totalDocs - clamped + 0.5) / (clamped + 0.5));
    }
}
