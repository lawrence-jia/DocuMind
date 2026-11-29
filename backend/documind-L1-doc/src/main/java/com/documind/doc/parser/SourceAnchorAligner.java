package com.documind.doc.parser;

import org.jsoup.parser.Parser;

import java.util.*;

/**
 * Adapted from Tencent/WeKnora internal/sourceloc (MIT). Only complete, unambiguous units are
 * anchored.
 */
public final class SourceAnchorAligner {
    private SourceAnchorAligner() {}

    public record Unit(String text, Map<String, Object> locator) {}

    private record Normalized(String text, int[] start, int[] end) {}

    public static List<DocumentExtraction.SourceBlock> align(String markdown, List<Unit> units) {
        var normalized = normalize(markdown, true);
        var counts = new HashMap<String, Integer>();
        var keys = new ArrayList<String>();
        for (var unit : units) {
            String key = normalize(unit.text(), false).text();
            keys.add(key);
            counts.merge(key, 1, Integer::sum);
        }
        var longKeys = new HashMap<String, List<String>>();
        var shortKeys = new HashMap<Integer, List<String>>();
        for (String key : counts.keySet())
            if (key.codePointCount(0, key.length()) >= 2) {
                if (key.length() >= 16)
                    longKeys.computeIfAbsent(key.substring(0, 16), k -> new ArrayList<>()).add(key);
                else shortKeys.computeIfAbsent(key.codePointAt(0), k -> new ArrayList<>()).add(key);
            }
        var matches = new HashMap<String, List<Integer>>();
        String haystack = normalized.text();
        for (int at = 0;
                at < haystack.length();
                at += Character.charCount(haystack.codePointAt(at))) {
            var candidates =
                    new ArrayList<>(shortKeys.getOrDefault(haystack.codePointAt(at), List.of()));
            if (at + 16 <= haystack.length())
                candidates.addAll(
                        longKeys.getOrDefault(haystack.substring(at, at + 16), List.of()));
            for (String key : candidates)
                if (haystack.startsWith(key, at) && boundary(haystack, at, key)) {
                    var positions = matches.computeIfAbsent(key, k -> new ArrayList<>());
                    if (positions.size() <= counts.get(key)) positions.add(at);
                }
        }
        var blocks = new ArrayList<DocumentExtraction.SourceBlock>();
        int cursor = 0;
        for (int i = 0; i < units.size(); i++) {
            String key = keys.get(i);
            var positions = matches.get(key);
            if (positions == null || positions.size() != counts.get(key)) continue;
            int found = Collections.binarySearch(positions, cursor);
            if (found < 0) found = -found - 1;
            if (found >= positions.size()) continue;
            int at = positions.get(found), end = at + key.length();
            var locator = new LinkedHashMap<>(units.get(i).locator());
            locator.put("mapping", "exact");
            blocks.add(
                    new DocumentExtraction.SourceBlock(
                            normalized.start()[at], normalized.end()[end - 1], locator));
            cursor = end;
        }
        return blocks;
    }

    public static String visibleKey(String markdown) {
        return normalize(markdown, true).text();
    }

    private static boolean boundary(String text, int at, String key) {
        return !(Character.isDigit(key.charAt(0))
                        && at > 0
                        && Character.isDigit(text.charAt(at - 1)))
                && !(Character.isDigit(key.charAt(key.length() - 1))
                        && at + key.length() < text.length()
                        && Character.isDigit(text.charAt(at + key.length())));
    }

    private static Normalized normalize(String value, boolean markdown) {
        var text = new StringBuilder();
        var starts = new ArrayList<Integer>();
        var ends = new ArrayList<Integer>();
        int[] points = value.codePoints().toArray();
        for (int i = 0; i < points.length; i++) {
            int cp = points[i];
            if (markdown
                    && cp == '<'
                    && i + 1 < points.length
                    && (Character.isLetter(points[i + 1])
                            || points[i + 1] == '/'
                            || points[i + 1] == '!')) {
                int close = find(points, '>', i + 1, 4096);
                if (close >= 0) {
                    i = close;
                    continue;
                }
            }
            if (markdown && cp == ']' && i + 1 < points.length && points[i + 1] == '(') {
                int close = find(points, ')', i + 2, 1024 * 1024);
                if (close >= 0) {
                    i = close;
                    continue;
                }
            }
            if (markdown && cp == '&') {
                int close = find(points, ';', i + 1, 32);
                if (close >= 0) {
                    String entity = new String(points, i, close - i + 1),
                            decoded = Parser.unescapeEntities(entity, false);
                    if (!decoded.equals(entity)) {
                        for (int rune : decoded.codePoints().toArray())
                            if (Character.isLetterOrDigit(rune) || "<>=≤≥≠".indexOf(rune) >= 0)
                                emit(text, starts, ends, Character.toLowerCase(rune), i, close + 1);
                        i = close;
                        continue;
                    }
                }
            }
            if (cp >= 0xff01 && cp <= 0xff5e) cp -= 0xfee0;
            boolean keep = Character.isLetterOrDigit(cp);
            if (".,:/+−-%‰<>=≤≥≠".indexOf(cp) >= 0) {
                int before = i - 1, after = i + 1;
                while (before >= 0 && (points[before] == ' ' || points[before] == '\t')) before--;
                while (after < points.length && (points[after] == ' ' || points[after] == '\t'))
                    after++;
                boolean previous = before >= 0 && Character.isDigit(points[before]),
                        next = after < points.length && Character.isDigit(points[after]);
                keep =
                        "<>=≤≥≠".indexOf(cp) >= 0
                                || ".,/:".indexOf(cp) >= 0 && previous && next
                                || "+−-".indexOf(cp) >= 0 && next
                                || "%‰".indexOf(cp) >= 0 && previous;
                if (cp == '−') cp = '-';
            }
            if (keep) emit(text, starts, ends, Character.toLowerCase(cp), i, i + 1);
        }
        return new Normalized(
                text.toString(),
                starts.stream().mapToInt(Integer::intValue).toArray(),
                ends.stream().mapToInt(Integer::intValue).toArray());
    }

    private static int find(int[] points, int target, int from, int limit) {
        for (int i = from; i < Math.min(points.length, from + limit); i++)
            if (points[i] == target) return i;
        return -1;
    }

    private static void emit(
            StringBuilder text,
            List<Integer> starts,
            List<Integer> ends,
            int rune,
            int from,
            int to) {
        text.appendCodePoint(rune);
        for (int i = 0; i < Character.charCount(rune); i++) {
            starts.add(from);
            ends.add(to);
        }
    }
}
