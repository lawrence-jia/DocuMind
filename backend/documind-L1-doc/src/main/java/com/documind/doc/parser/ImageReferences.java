package com.documind.doc.parser;

import java.util.*;
import java.util.regex.Pattern;

/** Image destinations in rendered Markdown/HTML, excluding code examples. */
public final class ImageReferences {
    private ImageReferences() {}

    public record Reference(int start, int end, String value) {}

    public static List<Reference> scan(String markdown) {
        var result = new ArrayList<Reference>();
        var code = MarkdownEdits.codeSpans(markdown);
        var image =
                Pattern.compile(
                                "!\\[(?:\\\\.|[^\\]\\n])*]\\(\\s*(?:<([^>\\n]+)>|([^\\s)]+))(?:[ \\t]+(?:\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|\\([^\\n)]*\\)))?[ \\t]*\\)")
                        .matcher(markdown);
        while (image.find())
            if (!MarkdownEdits.inside(image.start(), code) && !escaped(markdown, image.start())) {
                int group = image.group(1) != null ? 1 : 2;
                result.add(new Reference(image.start(group), image.end(group), image.group(group)));
            }
        var html =
                Pattern.compile("(?is)<img\\b[^>]*?\\bsrc\\s*=\\s*(['\"])(.*?)\\1[^>]*>")
                        .matcher(markdown);
        while (html.find())
            if (!MarkdownEdits.inside(html.start(), code))
                result.add(new Reference(html.start(2), html.end(2), html.group(2)));
        result.sort(Comparator.comparingInt(Reference::start));
        return result;
    }

    private static boolean escaped(String value, int start) {
        int slashes = 0;
        for (int i = start - 1; i >= 0 && value.charAt(i) == '\\'; i--) slashes++;
        return slashes % 2 == 1;
    }
}
