package com.documind.kb.service.impl;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SAG2-aligned lexical tokenizer for mixed Chinese/English technical documents.
 *
 * <p>Preserves compound identifiers (e.g. {@code RFC-123}, {@code v2.1}, {@code half-ounce}) along
 * with their sub-tokens, emits CJK bigrams/trigrams to avoid single-character stopword noise, and
 * filters high-frequency bilingual stopwords.
 */
public final class Sag2LexicalTokenizer {
    private static final int MAX_QUERY_TERMS = 80;

    private static final Pattern TOKEN_RUN =
            Pattern.compile(
                    "[\\p{IsHan}]+|[a-z0-9]+(?:[._-][a-z0-9]+)*%?|[[\\p{L}\\p{N}]&&[^\\p{IsHan}]]+");
    private static final Pattern COMPOUND_SEPARATOR = Pattern.compile("[._-]+");
    private static final Pattern HAS_ALNUM = Pattern.compile("[a-z0-9]");

    static final Set<String> STOPWORDS =
            Set.of(
                    "的", "了", "是", "在", "和", "与", "或", "哪", "什么", "哪个", "哪些", "如何",
                    "怎么", "为什么", "是否", "这", "那", "一个", "一种", "请", "我", "你", "他", "它",
                    "吗", "呢", "吧", "地", "得",
                    "the", "a", "an", "of", "in", "on", "at", "to", "for", "and", "or", "is", "are",
                    "was", "were", "be", "by", "with", "from", "which", "what", "who", "how",
                    "when", "where", "does", "do", "did", "that", "this", "it", "as");

    private Sag2LexicalTokenizer() {}

    public static List<String> tokenize(String text) {
        return tokenizeInternal(text, true);
    }

    public static List<String> tokenizeQuery(String query) {
        List<String> filtered = deduplicate(tokenizeInternal(query, true));
        if (!filtered.isEmpty()) {
            return filtered;
        }
        return deduplicate(tokenizeInternal(query, false));
    }

    private static List<String> deduplicate(List<String> tokens) {
        if (tokens.isEmpty()) {
            return List.of();
        }
        var unique = new LinkedHashSet<String>();
        for (String token : tokens) {
            unique.add(token);
            if (unique.size() >= MAX_QUERY_TERMS) {
                break;
            }
        }
        return List.copyOf(unique);
    }

    private static List<String> tokenizeInternal(String text, boolean filterStopwords) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String normalized =
                Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        var out = new ArrayList<String>();
        Matcher matcher = TOKEN_RUN.matcher(normalized);
        while (matcher.find()) {
            String run = matcher.group();
            if (run.isEmpty()) {
                continue;
            }
            if (isHanRun(run)) {
                emitCjkTokens(run, filterStopwords, out);
            } else {
                emitLatinOrCompoundTokens(run, filterStopwords, out);
            }
        }
        return out;
    }

    private static boolean isHanRun(String run) {
        return Character.UnicodeScript.of(run.codePointAt(0)) == Character.UnicodeScript.HAN;
    }

    private static void emitCjkTokens(String run, boolean filterStopwords, List<String> out) {
        int[] cps = run.codePoints().toArray();
        if (cps.length == 1) {
            addIfAccepted(run, filterStopwords, out);
            return;
        }
        for (int i = 0; i + 2 <= cps.length; i++) {
            addIfAccepted(new String(cps, i, 2), filterStopwords, out);
        }
        for (int i = 0; i + 3 <= cps.length; i++) {
            addIfAccepted(new String(cps, i, 3), filterStopwords, out);
        }
    }

    private static void emitLatinOrCompoundTokens(
            String run, boolean filterStopwords, List<String> out) {
        if (COMPOUND_SEPARATOR.matcher(run).find()) {
            for (String part : COMPOUND_SEPARATOR.split(run)) {
                if (part.length() >= 2 && HAS_ALNUM.matcher(part).find()) {
                    addIfAccepted(part, filterStopwords, out);
                }
            }
        }
        addIfAccepted(run, filterStopwords, out);
    }

    private static void addIfAccepted(String token, boolean filterStopwords, List<String> out) {
        if (token.isEmpty()) {
            return;
        }
        if (filterStopwords && STOPWORDS.contains(token)) {
            return;
        }
        out.add(token);
    }
}
