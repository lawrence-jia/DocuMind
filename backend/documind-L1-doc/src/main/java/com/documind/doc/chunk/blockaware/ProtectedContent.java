package com.documind.doc.chunk.blockaware;

import com.documind.doc.parser.*;

import java.util.*;
import java.util.regex.Pattern;

/** Protection / 7500-rune guard / continued table headers follow WeKnora chunker. */
final class ProtectedContent {
    static final int MAXIMUM = 7500;

    record Region(int start, int end, String header) {}

    static List<Region> regions(String text) {
        var all = new ArrayList<Region>();
        var codeSpans = MarkdownEdits.codeSpans(text);
        for (var code : codeSpans) all.add(new Region(code.start(), code.end(), ""));
        for (String expression :
                List.of(
                        "(?s)\\$\\$.*?\\$\\$",
                        "!?\\[[^\\]\\n]{0,200}\\]\\([^\\)\\n]{1,500}\\)",
                        "(?is)<img\\b[^>]{1,65536}>")) {
            var match = Pattern.compile(expression).matcher(text);
            while (match.find()) all.add(new Region(match.start(), match.end(), ""));
        }
        // Balanced HTML tables: keep nested content within the outer table.
        var tags = Pattern.compile("(?is)</?table\\b[^>]*>").matcher(text);
        int depth = 0, begin = 0;
        while (tags.find()) {
            if (MarkdownEdits.inside(tags.start(), codeSpans)) continue;
            if (!tags.group().startsWith("</")) {
                if (depth++ == 0) begin = tags.start();
            } else if (depth > 0 && --depth == 0) all.add(new Region(begin, tags.end(), ""));
        }
        // Header + delimiter + contiguous rows, with escaped/code-span pipes preserved verbatim.
        var lines = Pattern.compile("(?dm)^.*(?:\\n|$)").matcher(text);
        var rows = new ArrayList<Region>();
        while (lines.find())
            if (lines.end() > lines.start()) rows.add(new Region(lines.start(), lines.end(), ""));
        for (int i = 0; i + 1 < rows.size(); i++) {
            String header = line(text, rows.get(i)), separator = line(text, rows.get(i + 1));
            if (!header.contains("|")
                    || !separator.matches(
                            "\\s*\\|?\\s*:?-{3,}:?\\s*(?:\\|\\s*:?-{3,}:?\\s*)+\\|?\\s*")) continue;
            begin = rows.get(i).start();
            if (MarkdownEdits.inside(begin, codeSpans)) continue;
            int last = i + 1;
            while (last + 1 < rows.size()
                    && line(text, rows.get(last + 1)).contains("|")
                    && !line(text, rows.get(last + 1)).isBlank()) last++;
            all.add(
                    new Region(
                            begin,
                            rows.get(last).end(),
                            text.substring(begin, rows.get(i + 1).end())));
            i = last;
        }
        all.sort(
                Comparator.comparingInt(Region::start)
                        .thenComparing(Comparator.comparingInt(Region::end).reversed()));
        var result = new ArrayList<Region>();
        int cursor = 0;
        for (var region : all)
            if (region.start() >= cursor) {
                result.add(
                        new Region(
                                text.codePointCount(0, region.start()),
                                text.codePointCount(0, region.end()),
                                region.header()));
                cursor = region.end();
            }
        return result;
    }

    private static String line(String text, Region row) {
        return text.substring(row.start(), row.end()).stripTrailing();
    }
}
