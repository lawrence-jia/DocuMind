package com.documind.kb.service.impl;

import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Extracts high-value vocabulary terms for Table 1 ({@code t_kb_term_embedding}) and filters query
 * terms eligible for vector-based term expansion.
 *
 * <p>Short ASCII abbreviations (length <= 4, e.g. {@code k8s}, {@code rag}, {@code llm}) are
 * intentionally excluded from vector expansion because short-acronym embeddings suffer from
 * sibling-category drift (e.g. {@code k8s <-> k3s}); they are handled by Table 2
 * ({@code t_query_term_mapping}) instead.
 */
public final class KbTermVocabularyExtractor {
    private static final int MAX_TERMS_PER_DOCUMENT = 500;
    private static final int MAX_TERM_LENGTH = 64;
    private static final int MIN_ASCII_EXPANSION_LENGTH = 5;

    private static final Pattern PURE_NUMBER = Pattern.compile("^[0-9._%+-]+$");
    private static final Pattern ASCII_TOKEN = Pattern.compile("^[a-z0-9._-]+$");
    private static final Pattern HAS_HAN = Pattern.compile("\\p{IsHan}");
    private static final Pattern CJK_PHRASE = Pattern.compile("[\\p{IsHan}]{2,6}");
    private static final Pattern LATIN_WORD =
            Pattern.compile("[a-z][a-z0-9]*(?:[._-][a-z0-9]+)*");

    private KbTermVocabularyExtractor() {}

    /** Extracts unique normalized vocabulary terms from a document's title and chunk contents. */
    public static List<String> extractDocumentTerms(String title, List<String> chunkTexts) {
        var terms = new LinkedHashSet<String>();
        collectFromText(title, terms);
        if (chunkTexts != null) {
            for (String text : chunkTexts) {
                if (terms.size() >= MAX_TERMS_PER_DOCUMENT) {
                    break;
                }
                collectFromText(text, terms);
            }
        }
        return List.copyOf(terms);
    }

    /** Extracts query terms eligible for high-threshold vocabulary vector expansion (Table 1). */
    public static List<String> extractEligibleQueryTerms(String question) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        var raw = new LinkedHashSet<String>();
        collectFromText(question, raw);
        var eligible = new LinkedHashSet<String>();
        for (String term : raw) {
            if (isEligibleForVectorExpansion(term)) {
                eligible.add(term);
            }
            if (eligible.size() >= 12) {
                break;
            }
        }
        return List.copyOf(eligible);
    }

    /**
     * Returns whether a normalized term should be expanded via Table 1 term embeddings.
     *
     * <p>Skips stopwords, pure numbers, single-char tokens, and short ASCII abbreviations (<= 4
     * chars) so those are routed to exact alias mapping (Table 2).
     */
    public static boolean isEligibleForVectorExpansion(String rawTerm) {
        if (rawTerm == null || rawTerm.isBlank()) {
            return false;
        }
        String term = normalize(rawTerm);
        if (term.isEmpty() || term.length() > MAX_TERM_LENGTH) {
            return false;
        }
        if (Sag2LexicalTokenizer.STOPWORDS.contains(term) || PURE_NUMBER.matcher(term).matches()) {
            return false;
        }
        if (HAS_HAN.matcher(term).find()) {
            int hanCount = term.codePointCount(0, term.length());
            return hanCount >= 2 && hanCount <= 6;
        }
        if (ASCII_TOKEN.matcher(term).matches()) {
            return term.length() >= MIN_ASCII_EXPANSION_LENGTH;
        }
        return term.codePointCount(0, term.length()) >= 3;
    }

    static String normalize(String text) {
        if (text == null) {
            return "";
        }
        return Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)
                .strip();
    }

    private static void collectFromText(String text, Set<String> out) {
        if (text == null || text.isBlank() || out.size() >= MAX_TERMS_PER_DOCUMENT) {
            return;
        }
        String normalized = normalize(text);
        var latin = LATIN_WORD.matcher(normalized);
        while (latin.find() && out.size() < MAX_TERMS_PER_DOCUMENT) {
            String token = latin.group();
            if (isEligibleForVectorExpansion(token)) {
                out.add(token);
            }
        }
        var cjk = CJK_PHRASE.matcher(normalized);
        while (cjk.find() && out.size() < MAX_TERMS_PER_DOCUMENT) {
            String run = cjk.group();
            int len = run.codePointCount(0, run.length());
            if (len <= 6 && isEligibleForVectorExpansion(run)) {
                out.add(run);
            }
            if (len > 3) {
                for (String gram : Sag2LexicalTokenizer.tokenize(run)) {
                    if (out.size() >= MAX_TERMS_PER_DOCUMENT) {
                        break;
                    }
                    if (isEligibleForVectorExpansion(gram)) {
                        out.add(gram);
                    }
                }
            }
        }
    }
}
