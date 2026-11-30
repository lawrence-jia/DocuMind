package com.documind.doc.chunk.blockaware;

import static com.documind.doc.chunk.blockaware.WeKnoraSplitter.*;

import java.util.*;
import java.util.regex.*;

/** Behavioral port of WeKnora splitter.go/header_tracker.go, including generated table context. */
final class WeKnoraLegacy {
    record Unit(String text, int start, int end) {}

    record Span(int start, int end) {}

    static Pattern re(String expression) {
        return Pattern.compile(
                expression.replace("\\s", "[\\t\\n\\f\\r ]").replace("\\S", "[^\\t\\n\\f\\r ]"),
                Pattern.UNIX_LINES);
    }

    private static final List<Pattern> PROTECTED =
            List.of(
                    re("(?s)\\$\\$.*?\\$\\$"),
                    re("!\\[[^\\]\\n]{0,200}\\]\\([^)\\n]{1,500}\\)"),
                    re("\\[[^\\]\\n]{1,200}\\]\\([^)\\n]{1,500}\\)"),
                    re(
                            "(?m)[ ]*(?:\\|[^|\\n]*)+\\|[\\r\\n]+\\s*(?:\\|\\s*:?-{3,}:?\\s*)+\\|[\\r\\n]+"),
                    re("(?m)[ ]*(?:\\|[^|\\n]*)+\\|[\\r\\n]+"),
                    re("(?s)```(?:\\w+)?[\\r\\n].*?```"),
                    re("`[^`\\r\\n]+`"));

    static List<Span> protectedSpans(String text) {
        var spans = new ArrayList<Span>();
        for (var pattern : PROTECTED) {
            var m = pattern.matcher(text);
            while (m.find()) spans.add(new Span(m.start(), m.end()));
        }
        spans.sort(
                Comparator.comparingInt(Span::start)
                        .thenComparing(Comparator.comparingInt(Span::end).reversed()));
        var result = new ArrayList<Span>();
        int cursor = 0, utf16 = 0, rune = 0;
        for (var s : spans)
            if (s.start >= cursor) {
                while (utf16 < s.start) {
                    utf16 += Character.charCount(text.codePointAt(utf16));
                    rune++;
                }
                int start = rune;
                while (utf16 < s.end) {
                    utf16 += Character.charCount(text.codePointAt(utf16));
                    rune++;
                }
                result.add(new Span(start, rune));
                cursor = s.end;
            }
        return result;
    }

    static List<Unit> pieces(String text, int offset, List<String> separators, int size) {
        if (text.isEmpty() || separators.isEmpty() || size > 0 && len(text) <= size)
            return List.of(new Unit(text, offset, offset + len(text)));
        for (int i = 0; i < separators.size(); i++) {
            String sep = separators.get(i);
            if (sep.isEmpty()) continue;
            int from = 0, found;
            var pieces = new ArrayList<String>();
            while ((found = text.indexOf(sep, from)) >= 0) {
                if (found > from) pieces.add(text.substring(from, found));
                pieces.add(sep);
                from = found + sep.length();
            }
            if (from < text.length()) pieces.add(text.substring(from));
            if (pieces.size() <= 1) continue;
            var result = new ArrayList<Unit>();
            int pos = offset;
            for (String p : pieces) {
                if (size > 0 && len(p) > size && i + 1 < separators.size())
                    result.addAll(
                            pieces(p, pos, separators.subList(i + 1, separators.size()), size));
                else result.add(new Unit(p, pos, pos + len(p)));
                pos += len(p);
            }
            return result;
        }
        return List.of(new Unit(text, offset, offset + len(text)));
    }

    static int splitEnd(int[] text, int start, int limit) {
        int end = start + limit;
        if (end >= text.length) return text.length;
        for (int i = end - 1; i > start && i > end - 200; i--)
            if (text[i] == '\n' || text[i] == ' ') return i + 1;
        return end;
    }

    static List<Unit> bounded(Unit unit, int maximum) {
        var out = new ArrayList<Unit>();
        int[] p = unit.text.codePoints().toArray();
        for (int start = 0; start < p.length; ) {
            int end = splitEnd(p, start, maximum);
            out.add(new Unit(part(p, start, end), unit.start + start, unit.start + end));
            start = end;
        }
        return out;
    }

    static List<Unit> hardBounded(Unit unit, int maximum) {
        var out = new ArrayList<Unit>();
        int[] p = unit.text.codePoints().toArray();
        for (int start = 0; start < p.length; ) {
            int end = start + maximum;
            if (end > p.length) end = p.length;
            else
                for (int n = end - 1; n > start && n > end - 200; n--)
                    if (p[n] == '\n' || p[n] == ' ') {
                        end = n + 1;
                        break;
                    }
            out.add(new Unit(part(p, start, end), unit.start + start, unit.start + end));
            start = end;
        }
        return out;
    }

    static List<C> split(String text, Config cfg) {
        var units = new ArrayList<Unit>();
        int[] points = text.codePoints().toArray();
        int cursor = 0;
        for (var span : protectedSpans(text)) {
            if (span.start > cursor)
                units.addAll(
                        pieces(
                                part(points, cursor, span.start),
                                cursor,
                                cfg.separators(),
                                cfg.size()));
            var u = new Unit(part(points, span.start, span.end), span.start, span.end);
            if (len(u.text) > 7500) units.addAll(hardBounded(u, 7500));
            else units.add(u);
            cursor = span.end;
        }
        if (cursor < points.length)
            units.addAll(
                    pieces(
                            part(points, cursor, points.length),
                            cursor,
                            cfg.separators(),
                            cfg.size()));
        if (cfg.budget() > 0) {
            var bounded = new ArrayList<Unit>();
            for (var u : units)
                if (len(u.text) > cfg.budget()) bounded.addAll(bounded(u, cfg.budget()));
                else bounded.add(u);
            units = bounded;
        }
        return merge(units, cfg.size(), cfg.overlap());
    }

    static C build(List<Unit> units) {
        return new C(text(units), "", units.get(0).start, units.get(units.size() - 1).end);
    }

    static String text(List<Unit> units) {
        var sb = new StringBuilder();
        for (var u : units) sb.append(u.text);
        return sb.toString();
    }

    static List<C> merge(List<Unit> units, int size, int overlap) {
        var output = new ArrayList<C>();
        var current = new ArrayList<Unit>();
        int count = 0;
        var tracker = new Headers();
        for (var u : units) {
            int n = len(u.text);
            if (n > 7500) {
                if (!current.isEmpty()) {
                    output.add(build(current));
                    current.clear();
                    count = 0;
                }
                tracker.update(u.text);
                for (var sub : hardBounded(u, 7500))
                    output.add(new C(sub.text, "", sub.start, sub.end));
                continue;
            }
            tracker.update(u.text);
            if (tracker.endedThisUnit && !current.isEmpty()) {
                output.add(build(current));
                current.clear();
                count = 0;
            }
            String headers = tracker.active;
            int headerLen = len(headers);
            if (headerLen > size) {
                headers = "";
                headerLen = 0;
            }
            if (count + n + headerLen > size && !current.isEmpty()) {
                output.add(build(current));
                current = new ArrayList<>(overlap(current, overlap, size, n));
                count = len(text(current));
                if (!headers.isEmpty() && headerLen + n <= size) {
                    while (!current.isEmpty() && count + n + headerLen > size)
                        count -= len(current.remove(0).text);
                    if (!headerPresent(headers, text(current), u.text)
                            && !mismatch(headers, u.text)) {
                        int start = current.isEmpty() ? u.start : current.get(0).start;
                        current.add(0, new Unit(headers, start, start));
                        count += headerLen;
                    }
                }
            }
            if (count + n > 7500 && !current.isEmpty()) {
                output.add(build(current));
                current.clear();
                count = 0;
            }
            current.add(u);
            count += n;
        }
        if (!current.isEmpty()) output.add(build(current));
        return output;
    }

    static List<Unit> overlap(List<Unit> current, int wanted, int size, int next) {
        int maximum = Math.min(wanted, size - next);
        if (maximum <= 0) return List.of();
        int remaining = maximum + 4;
        var reversed = new ArrayList<Unit>();
        for (int i = current.size() - 1; i >= 0 && remaining > 0; i--) {
            var u = current.get(i);
            int n = len(u.text);
            if (n == 0) continue;
            if (u.start == u.end || u.end - u.start != n) break;
            if (n <= remaining) {
                reversed.add(u);
                remaining -= n;
            } else {
                int start = n - remaining;
                reversed.add(
                        new Unit(
                                part(u.text.codePoints().toArray(), start, n),
                                u.start + start,
                                u.end));
                remaining = 0;
            }
        }
        Collections.reverse(reversed);
        String window = text(reversed);
        int cut = semanticBoundary(window, Math.max(0, len(window) - maximum));
        if (cut < 0) return List.of();
        var result = new ArrayList<Unit>();
        for (var u : reversed) {
            int n = len(u.text);
            if (cut >= n) {
                cut -= n;
                continue;
            }
            if (cut > 0) {
                u = new Unit(part(u.text.codePoints().toArray(), cut, n), u.start + cut, u.end);
                cut = 0;
            }
            result.add(u);
        }
        String tail = text(result);
        return len(tail) > 0 && len(tail) <= maximum && !strip(tail).isEmpty() ? result : List.of();
    }

    static int semanticBoundary(String text, int minimum) {
        int[] p = text.codePoints().toArray();
        var spans = protectedSpans(text);
        boolean[] paragraph = new boolean[p.length];
        int[] best = {-1, -1, Integer.MAX_VALUE};
        for (int i = 0; i < p.length; i++) {
            int width = 0;
            if (i + 3 < p.length
                    && p[i] == '\r'
                    && p[i + 1] == '\n'
                    && p[i + 2] == '\r'
                    && p[i + 3] == '\n') width = 4;
            else if (i + 1 < p.length && p[i] == '\n' && p[i + 1] == '\n') width = 2;
            if (width > 0) {
                consider(p, spans, minimum, i, i + width, 1, best);
                Arrays.fill(paragraph, i, i + width, true);
                i += width - 1;
            }
        }
        for (int i = 0; i < p.length; i++) {
            if (paragraph[i]) continue;
            if (p[i] == '\r' && i + 1 < p.length && p[i + 1] == '\n' && !paragraph[i + 1]) {
                consider(p, spans, minimum, i, i + 2, 2, best);
                i++;
            } else if (p[i] == '\n') consider(p, spans, minimum, i, i + 1, 2, best);
        }
        for (int i = 0; i < p.length; i++)
            if ("。？！".indexOf(p[i]) >= 0) consider(p, spans, minimum, i, i + 1, 3, best);
            else if (".?!".indexOf(p[i]) >= 0 && i + 1 < p.length && p[i + 1] == ' ')
                consider(p, spans, minimum, i, i + 2, 3, best);
        return best[1];
    }

    private static void consider(
            int[] p, List<Span> spans, int minimum, int start, int end, int priority, int[] best) {
        if (end < minimum || end >= p.length || strip(part(p, end, p.length)).isEmpty()) return;
        for (var s : spans) if (start >= s.start && start < s.end) return;
        if (priority < best[2] || priority == best[2] && start < best[0]) {
            best[0] = start;
            best[1] = end;
            best[2] = priority;
        }
    }

    static final Pattern START =
            re("(?si)^\\s*(?:\\|[^|\\n]*)+[\\r\\n]+\\s*(?:\\|\\s*:?-{3,}:?\\s*)+\\|?[\\r\\n]+$");
    static final Pattern END = re("(?si)^\\s*$|^\\s*[^|\\s].*$");
    static final Pattern ROW = re("(?m)^\\s*(?:\\|[^|\\n]*)+\\|\\s*$");

    static class Headers {
        String active = "";
        boolean pendingExtend, pendingBreak, endedThisUnit;

        void clear() {
            active = "";
            pendingExtend = false;
        }

        void update(String unit) {
            endedThisUnit = false;
            boolean ended = false;
            if (pendingBreak) {
                pendingBreak = false;
                if (!active.isEmpty()) {
                    if (firstColumns(unit) > 0) endedThisUnit = true;
                    clear();
                    ended = true;
                }
            }
            if (!active.isEmpty() && END.matcher(unit).find()) {
                clear();
                ended = true;
            }
            if (!active.isEmpty() && !pendingExtend) {
                if (paragraphEnd(unit)) pendingBreak = true;
                else if (mismatch(active, unit)) {
                    clear();
                    ended = true;
                    endedThisUnit = true;
                }
            }
            if (pendingExtend) {
                if (!active.isEmpty() && ROW.matcher(unit).find())
                    active = unit + separator(active);
                pendingExtend = false;
            }
            if (active.isEmpty() && !ended) {
                var m = START.matcher(unit);
                if (m.find()) {
                    active = m.group();
                    int newline = active.indexOf('\n');
                    pendingExtend =
                            newline >= 0
                                    && strip(active.substring(0, newline))
                                            .codePoints()
                                            .allMatch(c -> c == '|' || c == ' ' || c == '\t');
                }
            }
        }
    }

    static boolean paragraphEnd(String text) {
        int end = text.length();
        while (end > 0 && " \t\r".indexOf(text.charAt(end - 1)) >= 0) end--;
        String t = text.substring(0, end);
        return t.endsWith("\n\n") || t.endsWith("\r\n\r\n");
    }

    static String separator(String header) {
        for (String line : header.split("\n", -1)) if (line.contains("---")) return line + "\n";
        return "";
    }

    static List<String> cells(String line) {
        var parts = new ArrayList<String>();
        int start = 0, slashes = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\') {
                slashes++;
                continue;
            }
            if (c == '|' && slashes % 2 == 0) {
                parts.add(line.substring(start, i));
                start = i + 1;
            }
            slashes = 0;
        }
        parts.add(line.substring(start));
        return parts;
    }

    static int columns(String line) {
        line = strip(line);
        if (!line.startsWith("|")) return 0;
        var p = cells(line);
        if (!p.isEmpty() && strip(p.get(0)).isEmpty()) p.remove(0);
        if (!p.isEmpty() && strip(p.get(p.size() - 1)).isEmpty()) p.remove(p.size() - 1);
        return p.size();
    }

    static int firstColumns(String text) {
        for (String line : text.split("\n", -1)) {
            line = strip(line);
            if (!line.isEmpty() && ROW.matcher(line).find()) return columns(line);
        }
        return 0;
    }

    static int headerColumns(String header) {
        for (String line : header.split("\n", -1)) {
            line = strip(line);
            if (line.isEmpty() || line.contains("---")) continue;
            int n = columns(line);
            if (n > 0) return n;
        }
        return 0;
    }

    static boolean mismatch(String header, String next) {
        int a = headerColumns(header), b = firstColumns(next);
        return a > 0 && b > 0 && a != b;
    }

    static String columnRow(String header) {
        for (String line : header.split("\n", -1)) {
            line = strip(line);
            if (line.isEmpty() || line.contains("---")) continue;
            if (!line.codePoints().allMatch(c -> c == '|' || c == ' ' || c == '\t')) return line;
        }
        return "";
    }

    static boolean headerPresent(String header, String overlap, String unit) {
        if (overlap.contains(header) || unit.contains(header)) return true;
        String row = columnRow(header);
        return !row.isEmpty() && (overlap.contains(row) || unit.contains(row));
    }
}
