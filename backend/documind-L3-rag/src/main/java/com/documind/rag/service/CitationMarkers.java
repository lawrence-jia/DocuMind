package com.documind.rag.service;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** One parser for publication, abstention detection and selecting passages for review. */
public final class CitationMarkers {
    private CitationMarkers() {}

    private static final Pattern ENGLISH = Pattern.compile("(?i)\\[source\\h*([0-9]+)]");
    private static final Pattern EXPLICIT = Pattern.compile(
            "(?iu)[\\[【［]\\h*(?:来源|source\\b|source\\h*\\d)|<\\s*/?\\s*(?:context|retrieval)\\b");
    private static final Pattern TOKEN = Pattern.compile(
            "\\[(来源)?([0-9]+)]|【(来源)?([0-9]+)】");
    private static final Pattern CODE = Pattern.compile("(?s)```.*?```|~~~.*?~~~|`[^`\\r\\n]+`");
    private static final Pattern ARRAY = Pattern.compile("[a-zA-Z_$0-9)\\]]");
    private static final Pattern OTHER_NUMBER = Pattern.compile("[\\[【［]\\h*\\d+\\h*[\\]】］]");

    public static String normalize(String answer) {
        return answer == null ? "" : ENGLISH.matcher(answer).replaceAll("[来源$1]");
    }

    public record Parsed(int count, Set<Integer> indices) {}

    public static Parsed parse(String answer, int size) {
        String text = CODE.matcher(normalize(answer)).replaceAll(" code ");
        var matcher = TOKEN.matcher(text);
        var indices = new LinkedHashSet<Integer>();
        var rest = new StringBuilder();
        int count = 0;
        int end = 0;
        while (matcher.find()) {
            String digits = matcher.group(2) != null ? matcher.group(2) : matcher.group(4);
            boolean bare = matcher.group(1) == null && matcher.group(3) == null;
            if (bare && literal(text, matcher.start(), matcher.end(), digits, end)) {
                matcher.appendReplacement(rest, " number ");
                continue;
            }
            if (digits.length() > 4 || digits.startsWith("0") || Integer.parseInt(digits) > size)
                return new Parsed(-1, Set.of());
            count++;
            end = matcher.end();
            indices.add(Integer.parseInt(digits) - 1);
            matcher.appendReplacement(rest, "");
        }
        matcher.appendTail(rest);
        if (EXPLICIT.matcher(rest).find() || OTHER_NUMBER.matcher(rest).find()) return new Parsed(-1, Set.of());
        // A list of sources alone cannot be published. Review still needs the whole cited window.
        return new Parsed(rest.toString().isBlank() ? -1 : count, indices);
    }

    // Legacy bare references are accepted in prose, never as array indices, years or list headings.
    private static boolean literal(String s, int start, int end, String digits, int lastReference) {
        if (digits.length() == 4 && (digits.startsWith("1") || digits.startsWith("2"))) return true;
        if (start > lastReference && s.charAt(start) == '['
                && ARRAY.matcher(s).region(start - 1, start).matches()) return true;
        if (end < s.length() && s.charAt(end) == '(') return true; // Markdown link
        if (end >= s.length() || s.charAt(end) == '\n' || s.charAt(end) == '\r'
                || s.charAt(end) == '[' || s.charAt(end) == '【') return false;
        int i = start;
        while (i > 0 && (s.charAt(i - 1) == ' ' || s.charAt(i - 1) == '\t')) i--;
        if (i > 0 && s.charAt(i - 1) != '\n') return false;
        int next = end;
        while (next < s.length() && (s.charAt(next) == ' ' || s.charAt(next) == '\t')) next++;
        return next < s.length() && "\r\n[【".indexOf(s.charAt(next)) < 0;
    }

    static boolean safeGeneral(String body) {
        return body != null && !EXPLICIT.matcher(body).find() && parse(body, 0).count() == 0;
    }
}
