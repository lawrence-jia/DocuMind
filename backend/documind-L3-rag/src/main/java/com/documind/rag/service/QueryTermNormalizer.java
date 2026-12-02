package com.documind.rag.service;

import com.documind.rag.dao.mapper.QueryTermMappingMapper;
import com.documind.rag.dao.mapper.QueryTermMappingMapper.Rule;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

@Service
@RequiredArgsConstructor
public class QueryTermNormalizer {
    private static final int MAX_BIDIRECTIONAL_EXPANSIONS = 8;

    private final QueryTermMappingMapper mappings;

    public String normalize(String question) {
        var rules = mappings.selectEnabledGlobalRules();
        StringBuilder output = new StringBuilder();
        for (int offset = 0; offset < question.length();) {
            Rule found = null;
            for (Rule rule : rules) {
                if (rule.source() != null && !rule.source().isEmpty() && rule.target() != null
                        && question.startsWith(rule.source(), offset)) {
                    found = rule;
                    break;
                }
            }
            if (found == null) {
                int cp = question.codePointAt(offset);
                output.appendCodePoint(cp);
                offset += Character.charCount(cp);
            } else {
                output.append(found.target());
                offset += found.source().length();
            }
            if (output.codePointCount(0, output.length()) > 2000) return question;
        }
        String result = output.toString().strip();
        return result.isEmpty() ? question : result;
    }

    /**
     * Non-destructive bidirectional synonym expansion for lexical retrieval (Table 2).
     *
     * <p>Unlike {@link #normalize(String)}, this keeps original query terms intact and returns
     * matched counterpart terms in both directions ({@code source -> target} and
     * {@code target -> source}) so lexical recall succeeds regardless of which variant appears in
     * the document.
     */
    public List<String> expandBidirectional(String question) {
        return expandBidirectional(null, question);
    }

    /**
     * Non-destructive bidirectional synonym expansion scoped to global manual rules plus automatic
     * rules extracted for {@code kbId} (Table 2).
     */
    public List<String> expandBidirectional(String kbId, String question) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        var rules =
                (kbId == null || kbId.isBlank())
                        ? mappings.selectEnabledGlobalRules()
                        : mappings.selectEnabledRulesForKb(kbId);
        if ((rules == null || rules.isEmpty()) && kbId != null && !kbId.isBlank()) {
            rules = mappings.selectEnabledGlobalRules();
        }
        if (rules == null || rules.isEmpty()) {
            return List.of();
        }
        String lowerQuestion = question.toLowerCase(Locale.ROOT);
        var expanded = new LinkedHashSet<String>();
        for (Rule rule : rules) {
            if (expanded.size() >= MAX_BIDIRECTIONAL_EXPANSIONS) {
                break;
            }
            if (rule == null
                    || rule.source() == null
                    || rule.source().isBlank()
                    || rule.target() == null
                    || rule.target().isBlank()) {
                continue;
            }
            String src = rule.source().strip();
            String tgt = rule.target().strip();
            String lowerSrc = src.toLowerCase(Locale.ROOT);
            String lowerTgt = tgt.toLowerCase(Locale.ROOT);
            if (lowerSrc.equals(lowerTgt)) {
                continue;
            }
            if (containsTerm(lowerQuestion, lowerSrc) && !containsTerm(lowerQuestion, lowerTgt)) {
                expanded.add(tgt);
            } else if (containsTerm(lowerQuestion, lowerTgt)
                    && !containsTerm(lowerQuestion, lowerSrc)) {
                expanded.add(src);
            }
        }
        return List.copyOf(expanded);
    }

    private static boolean containsTerm(String lowerText, String lowerTerm) {
        int idx = lowerText.indexOf(lowerTerm);
        if (idx < 0) {
            return false;
        }
        if (!isAsciiAlnum(lowerTerm)) {
            return true;
        }
        while (idx >= 0) {
            boolean leftOk = idx == 0 || !isAsciiAlnumChar(lowerText.charAt(idx - 1));
            int end = idx + lowerTerm.length();
            boolean rightOk =
                    end == lowerText.length() || !isAsciiAlnumChar(lowerText.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            idx = lowerText.indexOf(lowerTerm, idx + 1);
        }
        return false;
    }

    private static boolean isAsciiAlnum(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (!isAsciiAlnumChar(value.charAt(i))) {
                return false;
            }
        }
        return !value.isEmpty();
    }

    private static boolean isAsciiAlnumChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }
}
