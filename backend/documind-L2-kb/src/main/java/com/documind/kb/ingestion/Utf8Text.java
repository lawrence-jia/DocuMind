package com.documind.kb.ingestion;

/** Java strings can contain unpaired surrogates; remove those and PostgreSQL NUL before storage. */
public final class Utf8Text {
    private Utf8Text() {}

    public static String clean(String text) {
        if (text == null) return null;
        var out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == 0) continue;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                    out.append(c).append(text.charAt(++i));
                }
            } else if (!Character.isLowSurrogate(c)) out.append(c);
        }
        return out.toString();
    }
}
