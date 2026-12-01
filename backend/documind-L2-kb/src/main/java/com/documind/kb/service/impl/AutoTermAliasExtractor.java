package com.documind.kb.service.impl;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-LLM, high-precision rule extractor for Table 2 ({@code t_query_term_mapping}).
 *
 * <p>Extracts grounded alias/abbreviation/cross-lingual mappings from document text using three
 * conservative patterns:
 * <ol>
 *   <li>Parenthetical definitions: {@code 检索增强生成（RAG）}, {@code Kubernetes (K8s)},
 *       {@code Retrieval-Augmented Generation (RAG)}, {@code 大语言模型（简称 LLM）}</li>
 *   <li>Explicit alias phrases: {@code ……，简称 XXX}, {@code ……，又称 XXX}, {@code ……，亦称 XXX}</li>
 *   <li>Glossary Markdown tables under headings containing 术语 / 缩写 / 简称 / Glossary / Acronym</li>
 * </ol>
 */
public final class AutoTermAliasExtractor {
    private static final int MAX_CANDIDATES_PER_DOC = 64;
    private static final int MIN_TERM_LENGTH = 2;
    private static final int MAX_TERM_LENGTH = 64;

    // Pattern 1a: Chinese term followed by parenthetical English/alphanumeric acronym or alias
    // e.g. 检索增强生成（RAG）, 大语言模型（简称 LLM）, 反向传播算法 (Backpropagation)
    private static final Pattern CJK_WITH_PAREN_ALIAS =
            Pattern.compile(
                    "([\\p{IsHan}]{2,16})\\s*[（(]\\s*(?:(?:简称|缩写为?|英文(?:简称)?|即|又称)[:：\\s]*)?([A-Za-z][A-Za-z0-9._\\- ]{1,48})\\s*[）)]");

    // Pattern 1b: English full term followed by parenthetical acronym/numeronym
    // e.g. Retrieval-Augmented Generation (RAG), Kubernetes (K8s), Large Language Model (LLM)
    private static final Pattern EN_WITH_PAREN_ACRONYM =
            Pattern.compile(
                    "([A-Za-z][A-Za-z0-9\\-]*(?:\\s+[A-Za-z][A-Za-z0-9\\-]*){0,5})\\s*[（(]\\s*(?:(?:abbr\\.|short for|简称)[:：\\s]*)?([A-Za-z][A-Za-z0-9]{1,11})\\s*[）)]");

    // Pattern 2: Explicit Chinese alias phrase
    // e.g. 检索增强生成，简称 RAG / 《差旅报销细则》，简称报销
    private static final Pattern EXPLICIT_ALIAS_PHRASE =
            Pattern.compile(
                    "([\\p{IsHan}A-Za-z0-9\\-]{2,24})[》”\"'）)]?[，,、\\s]*(?:简称|又称|亦称|俗称|缩写为)[：:为\\s]*[《\"“]?([\\p{IsHan}A-Za-z0-9._\\-]{2,24})[》\"”]?");

    // Pattern 3: Glossary markdown table header detection
    private static final Pattern GLOSSARY_HEADING =
            Pattern.compile("(?i)(?:术语|缩写|简称|缩略|glossary|acronym|terminology|abbreviations?)");

    private static final Pattern PURE_NUMBER = Pattern.compile("^[0-9._%+-]+$");
    private static final Pattern NUMERONYM = Pattern.compile("^([A-Za-z])([0-9]{1,2})([A-Za-z])$");
    private static final Pattern HAS_HAN = Pattern.compile("\\p{IsHan}");
    private static final Pattern ASCII_ACRONYM = Pattern.compile("^[A-Za-z][A-Za-z0-9]{1,11}$");
    private static final Pattern CJK_LEAD_IN =
            Pattern.compile(
                    "^(?:(?:本文|本章|本节|系统|平台|项目|我们|公司)?(?:主要)?(?:介绍|采用|使用|基于|通过|提出|针对|关于|包括|包含|支持|实现|提供|构建|设计|称为|叫做|即|是|为|的|与|和|及|对|在|将|把))+");

    private AutoTermAliasExtractor() {}

    public record ExtractedMapping(
            String sourceTerm, String targetTerm, double confidence, String evidence) {}

    public static List<ExtractedMapping> extract(String docTitle, List<String> chunkTexts) {
        var merged = new LinkedHashMap<String, ExtractedMapping>();
        if (docTitle != null && !docTitle.isBlank()) {
            extractFromText(docTitle, merged);
        }
        if (chunkTexts != null) {
            for (String text : chunkTexts) {
                if (merged.size() >= MAX_CANDIDATES_PER_DOC) {
                    break;
                }
                if (text != null && !text.isBlank()) {
                    extractFromText(text, merged);
                }
            }
        }
        return List.copyOf(merged.values());
    }

    private static void extractFromText(String rawText, LinkedHashMap<String, ExtractedMapping> out) {
        String text = Normalizer.normalize(rawText, Normalizer.Form.NFKC);

        // 1a. Chinese term + parenthetical English/acronym
        Matcher cjkParen = CJK_WITH_PAREN_ALIAS.matcher(text);
        while (cjkParen.find() && out.size() < MAX_CANDIDATES_PER_DOC) {
            String zh = trimCjkLeadIn(cleanTerm(cjkParen.group(1)));
            String inside = cleanTerm(cjkParen.group(2));
            // Support comma-separated inner form like "Large Language Model, LLM"
            String[] parts = inside.split("[,，/]");
            for (String part : parts) {
                String alias = cleanTerm(part);
                if (isValidTerm(zh) && isValidTerm(alias)) {
                    double conf = ASCII_ACRONYM.matcher(alias).matches() ? 0.94 : 0.90;
                    recordNormalized(alias, zh, conf, snippet(text, cjkParen.start(), cjkParen.end()), out);
                }
            }
        }

        // 1b. English full term + parenthetical acronym or numeronym
        Matcher enParen = EN_WITH_PAREN_ACRONYM.matcher(text);
        while (enParen.find() && out.size() < MAX_CANDIDATES_PER_DOC) {
            String full = cleanTerm(enParen.group(1));
            String abbr = cleanTerm(enParen.group(2));
            if (!isValidTerm(full) || !isValidTerm(abbr)) {
                continue;
            }
            if (isVerifiedAcronym(abbr, full)) {
                recordNormalized(abbr, full, 0.96, snippet(text, enParen.start(), enParen.end()), out);
            }
        }

        // 2. Explicit alias phrase
        Matcher phrase = EXPLICIT_ALIAS_PHRASE.matcher(text);
        while (phrase.find() && out.size() < MAX_CANDIDATES_PER_DOC) {
            String canonical = cleanTerm(phrase.group(1));
            String alias = cleanTerm(phrase.group(2));
            if (isValidTerm(canonical) && isValidTerm(alias)) {
                recordNormalized(alias, canonical, 0.92, snippet(text, phrase.start(), phrase.end()), out);
            }
        }

        // 3. Glossary Markdown tables
        extractGlossaryTables(text, out);
    }

    private static void extractGlossaryTables(
            String text, LinkedHashMap<String, ExtractedMapping> out) {
        if (!text.contains("|") || !GLOSSARY_HEADING.matcher(text).find()) {
            return;
        }
        String[] lines = text.split("\\R");
        boolean inGlossarySection = false;
        for (String line : lines) {
            if (out.size() >= MAX_CANDIDATES_PER_DOC) {
                break;
            }
            String trimmed = line.strip();
            if (trimmed.startsWith("#")) {
                inGlossarySection = GLOSSARY_HEADING.matcher(trimmed).find();
                continue;
            }
            if (!inGlossarySection || !trimmed.startsWith("|")) {
                continue;
            }
            // Skip separator lines like | --- | --- |
            if (trimmed.matches("^\\|[\\s:\\-|]+\\|?$")) {
                continue;
            }
            String[] cells = trimmed.split("\\|");
            if (cells.length < 3) {
                continue;
            }
            String col1 = cleanTerm(cells[1]);
            String col2 = cleanTerm(cells[2]);
            // Skip table header row
            if (GLOSSARY_HEADING.matcher(col1).find() || GLOSSARY_HEADING.matcher(col2).find()) {
                continue;
            }
            if (isValidTerm(col1) && isValidTerm(col2)) {
                recordNormalized(col1, col2, 0.93, snippet(trimmed, 0, trimmed.length()), out);
            }
        }
    }

    private static final java.util.Set<String> SHORT_ACRONYM_BLOCKLIST =
            java.util.Set.of(
                    "us", "uk", "eu", "in", "on", "to", "as", "is", "at", "or", "an", "by", "of",
                    "it", "no", "so", "up", "do", "go", "we", "he", "me", "my", "be", "if", "am",
                    "re");
    private static final java.util.Set<String> LEAD_STOPWORDS =
            java.util.Set.of(
                    "please", "see", "use", "for", "the", "and", "with", "from", "that", "this");

    /**
     * Verifies whether {@code abbr} is a genuine acronym or numeronym (e.g. {@code K8s} ->
     * {@code Kubernetes}, {@code RAG} -> {@code Retrieval-Augmented Generation}) of {@code full}.
     */
    static boolean isVerifiedAcronym(String abbr, String full) {
        if (abbr == null || full == null) {
            return false;
        }
        String a = abbr.toLowerCase(Locale.ROOT);
        String f = full.toLowerCase(Locale.ROOT);
        if (a.equals(f) || a.length() >= f.length()) {
            return false;
        }
        if (SHORT_ACRONYM_BLOCKLIST.contains(a)) {
            return false;
        }
        // Check numeronym like k8s -> kubernetes, i18n -> internationalization
        Matcher num = NUMERONYM.matcher(a);
        if (num.matches() && !f.contains(" ")) {
            char first = num.group(1).charAt(0);
            int middleCount = Integer.parseInt(num.group(2));
            char last = num.group(3).charAt(0);
            return f.charAt(0) == first
                    && f.charAt(f.length() - 1) == last
                    && f.length() == middleCount + 2;
        }
        // Check multi-word initials subsequence (e.g., RAG -> Retrieval-Augmented Generation)
        String[] rawWords = f.split("[\\s\\-]+");
        var words = new ArrayList<String>(rawWords.length);
        for (String w : rawWords) {
            if (!w.isEmpty()) {
                words.add(w);
            }
        }
        if (words.size() < 2 || words.size() > a.length() + 2) {
            return false;
        }
        if (LEAD_STOPWORDS.contains(words.get(0))) {
            return false;
        }
        if (words.get(0).charAt(0) != a.charAt(0)) {
            return false;
        }
        int ai = 0;
        for (String w : words) {
            if (ai < a.length() && w.charAt(0) == a.charAt(ai)) {
                ai++;
            }
        }
        return ai == a.length();
    }

    private static void recordNormalized(
            String first,
            String second,
            double confidence,
            String evidence,
            LinkedHashMap<String, ExtractedMapping> out) {
        if (first.equalsIgnoreCase(second)) {
            return;
        }
        // Canonical direction: shorter/alias term -> longer/canonical term
        String source;
        String target;
        if (first.length() <= second.length()) {
            source = first;
            target = second;
        } else {
            source = second;
            target = first;
        }
        String key = source.toLowerCase(Locale.ROOT) + "=>" + target.toLowerCase(Locale.ROOT);
        out.merge(
                key,
                new ExtractedMapping(source, target, confidence, evidence),
                (existing, candidate) ->
                        candidate.confidence() > existing.confidence() ? candidate : existing);
    }

    private static String trimCjkLeadIn(String term) {
        if (term == null || term.isBlank()) {
            return "";
        }
        String trimmed = CJK_LEAD_IN.matcher(term).replaceFirst("").strip();
        return trimmed.isEmpty() ? term : trimmed;
    }

    private static String cleanTerm(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replaceAll("^[\\s\"'“”‘’`*]+|[\\s\"'“”‘’`*]+$", "")
                .replaceAll("\\s+", " ")
                .strip();
    }

    private static boolean isValidTerm(String term) {
        if (term == null || term.isBlank()) {
            return false;
        }
        if (term.length() < MIN_TERM_LENGTH || term.length() > MAX_TERM_LENGTH) {
            return false;
        }
        String lower = term.toLowerCase(Locale.ROOT);
        if (Sag2LexicalTokenizer.STOPWORDS.contains(lower) || PURE_NUMBER.matcher(lower).matches()) {
            return false;
        }
        if (HAS_HAN.matcher(term).find() && term.codePointCount(0, term.length()) < 2) {
            return false;
        }
        return true;
    }

    private static String snippet(String text, int start, int end) {
        int from = Math.max(0, start - 20);
        int to = Math.min(text.length(), end + 20);
        String raw = text.substring(from, to).replaceAll("\\s+", " ").strip();
        return raw.length() > 240 ? raw.substring(0, 240) : raw;
    }
}
