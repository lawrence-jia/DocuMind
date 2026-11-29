package com.documind.rag.service;

import com.documind.rag.dao.mapper.QueryTermMappingMapper;
import com.documind.rag.dao.mapper.QueryTermMappingMapper.Rule;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class QueryTermNormalizer {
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
}
