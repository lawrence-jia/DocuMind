package com.documind.rag.retrieval;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of WeKnora's local low-recall query expansion ({@code chat_pipeline/query_expansion.go}).
 *
 * <p>Generates up to 5 zero-LLM keyword query variants when initial recall is below target topK:
 * stopword-stripped keywords, quoted phrases, delimiter-split segments, and question-word-stripped
 * text. Intended for keyword-only fallback retrieval.
 */
public final class WeKnoraQueryExpander {
    private static final int MAX_EXPANSIONS = 5;

    private static final Set<String> STOPWORDS =
            Set.of(
                    "的", "是", "在", "了", "和", "与", "或",
                    "a", "an", "the", "is", "are", "was", "were",
                    "be", "been", "being", "have", "has", "had",
                    "do", "does", "did", "will", "would", "could",
                    "should", "may", "might", "must", "can",
                    "to", "of", "in", "for", "on", "with", "at",
                    "by", "from", "as", "into", "through", "about",
                    "what", "how", "why", "when", "where", "which",
                    "who", "whom", "whose");

    private static final Pattern LEADING_QUESTION_WORDS =
            Pattern.compile(
                    "^(什么是|什么|如何|怎么|怎样|为什么|为何|哪个|哪些|谁|何时|何地|请问|请告诉我|帮我|我想知道|我想了解)");

    private static final Pattern QUOTED_PHRASE =
            Pattern.compile("[\"'“”‘’「」『』]([^\"'“”‘’「」『』]+)[\"'“”‘’「」『』]");

    private static final Pattern DELIMITERS = Pattern.compile("[,，;；、。！？!?\\s]+");

    private WeKnoraQueryExpander() {}

    public static List<String> expand(String query) {
        if (query == null) {
            return List.of();
        }
        String trimmed = query.trim();
        if (trimmed.isEmpty()) {
            return List.of();
        }

        var seen = new LinkedHashSet<String>();
        seen.add(trimmed.toLowerCase(Locale.ROOT));
        var variants = new ArrayList<String>(MAX_EXPANSIONS);

        // 1. Stopword-stripped keyword variant
        var keywords = extractKeywords(trimmed);
        if (keywords.size() >= 2) {
            addIfNew(String.join(" ", keywords), seen, variants);
        }

        // 2. Quoted phrases
        Matcher quoted = QUOTED_PHRASE.matcher(trimmed);
        while (quoted.find()) {
            String phrase = quoted.group(1);
            if (phrase != null && phrase.length() > 2) {
                addIfNew(phrase, seen, variants);
            }
        }

        // 3. Delimiter-split segments
        for (String seg : DELIMITERS.split(trimmed)) {
            String cleanedSeg = seg.trim();
            if (cleanedSeg.length() > 5) {
                addIfNew(cleanedSeg, seen, variants);
            }
        }

        // 4. Leading Chinese question-word removal
        String withoutQuestionWords = LEADING_QUESTION_WORDS.matcher(trimmed).replaceFirst("").trim();
        if (!withoutQuestionWords.equals(trimmed)) {
            addIfNew(withoutQuestionWords, seen, variants);
        }

        return variants.size() > MAX_EXPANSIONS ? List.copyOf(variants.subList(0, MAX_EXPANSIONS)) : List.copyOf(variants);
    }

    private static void addIfNew(String candidate, Set<String> seen, List<String> variants) {
        if (variants.size() >= MAX_EXPANSIONS || candidate == null) {
            return;
        }
        String s = candidate.trim();
        if (s.length() < 3) {
            return;
        }
        String key = s.toLowerCase(Locale.ROOT);
        if (seen.add(key)) {
            variants.add(s);
        }
    }

    private static List<String> extractKeywords(String text) {
        var tokens = tokenize(text);
        var keywords = new ArrayList<String>(tokens.size());
        for (String token : tokens) {
            String lower = token.toLowerCase(Locale.ROOT);
            if (!STOPWORDS.contains(lower) && token.codePointCount(0, token.length()) > 1) {
                keywords.add(token);
            }
        }
        return keywords;
    }

    private static List<String> tokenize(String text) {
        var tokens = new ArrayList<String>();
        var current = new StringBuilder();
        boolean currentIsHan = false;

        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            boolean isHan = Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN;
            if (isHan) {
                if (current.length() > 0 && !currentIsHan) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                currentIsHan = true;
                current.appendCodePoint(cp);
            } else if (Character.isLetterOrDigit(cp)) {
                if (current.length() > 0 && currentIsHan) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                currentIsHan = false;
                current.appendCodePoint(cp);
            } else if (current.length() > 0) {
                tokens.add(current.toString());
                current.setLength(0);
                currentIsHan = false;
            }
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }
}
