package com.documind.doc.parser;

import java.util.*;
import java.util.regex.Pattern;

/** Applies UTF-16 edits while maintaining the public Unicode-codepoint source contract. */
public final class MarkdownEdits {
    private MarkdownEdits() {}

    public record Edit(int start, int end, String replacement) {}

    public record Span(int start, int end) {
        public boolean contains(int offset) {
            return start <= offset && offset < end;
        }
    }

    public static List<Span> codeSpans(String text) {
        var spans = new ArrayList<Span>();
        var fence = Pattern.compile("(?m)^ {0,3}(`{3,}|~{3,})[^\\n]*\\n").matcher(text);
        int from = 0;
        while (fence.find(from)) {
            String marker = fence.group(1);
            var close =
                    Pattern.compile(
                                    "(?m)^ {0,3}"
                                            + Pattern.quote(marker.substring(0, 1))
                                            + "{"
                                            + marker.length()
                                            + ",}[ \\t]*$")
                            .matcher(text);
            int end = close.find(fence.end()) ? close.end() : text.length();
            spans.add(new Span(fence.start(), end));
            from = end;
        }
        for (int i = 0; i < text.length(); ) {
            int begin = text.indexOf('`', i);
            if (begin < 0) break;
            Span containing = null;
            for (var span : spans)
                if (span.contains(begin)) {
                    containing = span;
                    break;
                }
            if (containing != null) {
                i = containing.end();
                continue;
            }
            int run = begin;
            while (run < text.length() && text.charAt(run) == '`') run++;
            String marker = text.substring(begin, run);
            int close = text.indexOf(marker, run);
            while (close >= 0
                    && (close > 0 && text.charAt(close - 1) == '`'
                            || close + marker.length() < text.length()
                                    && text.charAt(close + marker.length()) == '`'))
                close = text.indexOf(marker, close + marker.length());
            if (close >= 0) {
                spans.add(new Span(begin, close + marker.length()));
                i = close + marker.length();
            } else i = run;
        }
        return spans;
    }

    public static boolean inside(int offset, List<Span> spans) {
        return spans.stream().anyMatch(s -> s.contains(offset));
    }

    public static DocumentExtraction apply(DocumentExtraction source, List<Edit> edits) {
        if (edits.isEmpty()) return source;
        edits = new ArrayList<>(edits);
        edits.sort(Comparator.comparingInt(Edit::start));
        var out = new StringBuilder();
        int cursor = 0;
        for (var edit : edits) {
            if (edit.start() < cursor
                    || edit.end() < edit.start()
                    || edit.end() > source.markdown().length())
                throw new IllegalArgumentException("重叠或无效的正文改写");
            out.append(source.markdown(), cursor, edit.start()).append(edit.replacement());
            cursor = edit.end();
        }
        out.append(source.markdown(), cursor, source.markdown().length());
        int[] points = new int[source.markdown().length() + 1];
        int position = 0;
        for (int i = 0; i < source.markdown().length(); ) {
            int width = Character.charCount(source.markdown().codePointAt(i));
            for (int j = 0; j < width; j++) points[i + j] = position;
            i += width;
            points[i] = ++position;
        }
        var mapped = new ArrayList<MappedEdit>();
        int delta = 0;
        for (var edit : edits) {
            int start = points[edit.start()],
                    end = points[edit.end()],
                    length = edit.replacement().codePointCount(0, edit.replacement().length());
            mapped.add(new MappedEdit(start, end, start + delta, length));
            delta += length - (end - start);
        }
        var blocks = new ArrayList<DocumentExtraction.SourceBlock>();
        for (var block : source.sourceBlocks()) {
            int start = map(block.start(), mapped, false), end = map(block.end(), mapped, true);
            if (end > start)
                blocks.add(new DocumentExtraction.SourceBlock(start, end, block.locator()));
        }
        return new DocumentExtraction(
                out.toString(), source.engine(), source.metadata(), blocks, source.assets());
    }

    private record MappedEdit(int start, int end, int outputStart, int length) {}

    private static int map(int point, List<MappedEdit> edits, boolean endBias) {
        int low = 0, high = edits.size() - 1, index = -1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            if (edits.get(middle).start() < point) {
                index = middle;
                low = middle + 1;
            } else high = middle - 1;
        }
        if (index < 0) return point;
        var edit = edits.get(index);
        if (point < edit.end()) return edit.outputStart() + (endBias ? edit.length() : 0);
        return edit.outputStart() + edit.length() + point - edit.end();
    }
}
