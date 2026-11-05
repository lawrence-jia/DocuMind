package com.documind.rag.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class QueryTermNormalizer {
    private final JdbcTemplate jdbc;

    public String normalize(String question) {
        var rules = jdbc.query("""
                SELECT source_term, target_term FROM t_query_term_mapping
                WHERE enabled=1 AND deleted=0 AND domain IS NULL AND match_type=1
                ORDER BY priority ASC, length(source_term) DESC, id ASC LIMIT 1000
                """, (row, index) -> new Rule(row.getString(1), row.getString(2)));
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

    private record Rule(String source, String target) { }
}
