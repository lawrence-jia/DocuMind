package com.documind.doc.chunk.blockaware;

import static com.documind.doc.chunk.blockaware.AdaptiveSplitter.*;
import static com.documind.doc.chunk.blockaware.BoundarySplitter.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

/**
 * Splits documents by structure and budget. AdaptiveSplitter maps results to source slices.
 */
final class ChunkSplitter {
    record C(String content, String header, int start, int end, int parentIndex) {
        C(String content, String header, int start, int end) {
            this(content, header, start, end, -1);
        }
    }

    record Pass(List<C> chunks, Diagnostics diagnostics) {}

    record Output(List<C> children, List<C> parents, Diagnostics diagnostics) {}

    record Config(
            String strategy,
            int size,
            int overlap,
            int tokens,
            List<String> separators,
            List<String> languages) {
        int budget() {
            double ratio =
                    switch (languages.isEmpty() ? "mixed" : languages.get(0)) {
                        case "en" -> 4;
                        case "de" -> 4.5;
                        case "zh" -> 1.7;
                        default -> 3;
                    };
            return tokens <= 0 ? 0 : (int) (tokens * ratio * .9);
        }

        Config normalized() {
            int size = this.size <= 0 ? 512 : this.size;
            int overlap = Math.max(0, this.overlap);
            int cap = budget();
            if (cap > 0) size = Math.min(size, cap);
            return new Config(
                    strategy,
                    size,
                    Math.min(overlap, size / 2),
                    tokens,
                    separators.isEmpty() ? List.of("\n\n", "\n", "。") : separators,
                    languages);
        }

        static Config from(AdaptiveOptions o) {
            return new Config(
                    o.strategy(),
                    o.chunkSize(),
                    o.overlapSize(),
                    o.tokenLimit(),
                    o.separators(),
                    o.languages());
        }
    }

    static int len(String s) {
        return s.codePointCount(0, s.length());
    }

    static String part(int[] p, int start, int end) {
        return new String(p, start, end - start);
    }

    static boolean space(int c) {
        return c >= 9 && c <= 13
                || c == 32
                || c == 0x85
                || c == 0xa0
                || c == 0x1680
                || c >= 0x2000 && c <= 0x200a
                || c == 0x2028
                || c == 0x2029
                || c == 0x202f
                || c == 0x205f
                || c == 0x3000;
    }

    static String strip(String s) {
        int a = 0, b = s.length();
        while (a < b && space(s.codePointAt(a))) a += Character.charCount(s.codePointAt(a));
        while (b > a && space(s.codePointBefore(b))) b -= Character.charCount(s.codePointBefore(b));
        return s.substring(a, b);
    }

    static final Pattern HEADING = re("^(#{1,6})\\s+(.+?)(?:[ \\t]+#+)?\\s*$"),
            NUMBERED =
                    re(
                            "^[ \\t]*(?:\\d+(?:\\.\\d+){1,3}\\.?|(?:\\d+|[IVX]{1,5})\\.)[ \\t]+\\S.{0,200}$"),
            CAPS = re("^[ \\t]*([A-ZÄÖÜ][A-ZÄÖÜ \\-]{3,80}):?\\s*$"),
            DIVIDER = re("^[ \\t]*(?:-{3,}|={3,}|\\*{3,}|_{3,})[ \\t]*$"),
            FOOTER =
                    re(
                            "(?i)^[ \\t]*(?:Seite|Page|页码?)\\s+\\d+(?:\\s*(?:von|of|/)\\s*\\d+)?[ \\t]*$"),
            DE = re("^[ \\t]*(?:Kapitel|Abschnitt|Teil)\\s+(?:[0-9]+|[IVX]{1,5})[\\.: ].{0,200}$"),
            EN = re("^[ \\t]*(?:Chapter|Section|Part)\\s+(?:[0-9]+|[IVX]{1,5})[\\.: ].{0,200}$"),
            ZH = re("^[ \\t]*第[ \\t]*[一二三四五六七八九十百千零〇0-9]+[ \\t]*(?:章|节|節|部分|篇)[ \\t]?.{0,200}$");

    static class Fence {
        char marker;
        int width;
        boolean delimiter;

        boolean consume(String input) {
            boolean inside = width > 0;
            delimiter = false;
            String line = input.endsWith("\r") ? input.substring(0, input.length() - 1) : input;
            int indent = 0;
            while (indent < line.length() && line.charAt(indent) == ' ') indent++;
            if (indent > 3 || indent == line.length()) return inside;
            line = line.substring(indent);
            char mark = line.charAt(0);
            if (mark != '`' && mark != '~') return inside;
            int n = 0;
            while (n < line.length() && line.charAt(n) == mark) n++;
            if (n < 3) return inside;
            String rest = line.substring(n);
            if (inside) {
                if (mark == marker
                        && n >= width
                        && rest.chars().allMatch(c -> c == ' ' || c == '\t')) {
                    width = 0;
                    marker = 0;
                    delimiter = true;
                }
                return true;
            }
            if (mark == '`' && rest.contains("`")) return false;
            width = n;
            marker = mark;
            delimiter = true;
            return true;
        }
    }

    record Line(int start, int end, String text, boolean code, boolean delimiter, int level) {}

    static List<Line> lines(String text) {
        var out = new ArrayList<Line>();
        var fence = new Fence();
        int pos = 0;
        String[] rows = text.split("\n", -1);
        for (int i = 0; i < rows.length; i++) {
            String raw = rows[i];
            boolean code = fence.consume(raw);
            var m = HEADING.matcher(raw);
            int n = len(raw) + (i + 1 < rows.length ? 1 : 0);
            out.add(
                    new Line(
                            pos,
                            pos + n,
                            raw,
                            code,
                            fence.delimiter,
                            !code && m.matches() ? m.group(1).length() : 0));
            pos += n;
        }
        return out;
    }

    static Profile profile(String text) {
        if (text.isEmpty())
            return new Profile(0, 0, 0, 0, Map.of(), 0, 0, 0, 0, 0, 0, 0, false, false, 0, "mixed");
        var rows = lines(text);
        var headings = new TreeMap<Integer, Integer>();
        int h = 0, n = 0, ch = 0, caps = 0, visual = 0, codeChars = 0;
        boolean hasCode = false, tables = false;
        var lengths = new ArrayList<Integer>();
        for (var row : rows) {
            if (row.code) {
                hasCode = true;
                if (!row.delimiter) codeChars += len(row.text);
                continue;
            }
            lengths.add(len(row.text));
            if (row.level > 0) {
                headings.merge(row.level, 1, Integer::sum);
                h++;
                continue;
            }
            if (NUMBERED.matcher(row.text).matches()) n++;
            if (DE.matcher(row.text).matches()) ch++;
            if (EN.matcher(row.text).matches()) ch++;
            if (ZH.matcher(row.text).matches()) ch++;
            if (CAPS.matcher(row.text).matches()) caps++;
            if (DIVIDER.matcher(row.text).matches()) visual++;
            String trim = strip(row.text);
            tables |= trim.startsWith("|") && trim.endsWith("|");
        }
        double avg = lengths.stream().mapToInt(Integer::intValue).average().orElse(0), variance = 0;
        for (int l : lengths) variance += (l - avg) * (l - avg);
        int total = len(text);
        return new Profile(
                total,
                rows.size(),
                avg,
                lengths.isEmpty() ? 0 : Math.sqrt(variance / lengths.size()),
                headings,
                h,
                n,
                ch,
                caps,
                (int) text.chars().filter(c -> c == '\f').count(),
                visual,
                count(text, "\n\n\n"),
                tables,
                hasCode,
                (double) codeChars / total,
                language(sample(text, 4096)));
    }

    static int count(String text, String needle) {
        int n = 0, from = 0, at;
        while ((at = text.indexOf(needle, from)) >= 0) {
            n++;
            from = at + needle.length();
        }
        return n;
    }

    static String sample(String text, int bytes) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        return new String(data, 0, Math.min(data.length, bytes), StandardCharsets.UTF_8);
    }

    static String language(String text) {
        int cjk = 0, latin = 0, umlaut = 0;
        for (int p : text.codePoints().toArray()) {
            var script = Character.UnicodeScript.of(p);
            if (script == Character.UnicodeScript.HAN
                    || script == Character.UnicodeScript.HANGUL
                    || script == Character.UnicodeScript.HIRAGANA
                    || script == Character.UnicodeScript.KATAKANA) cjk++;
            else if ("äöüÄÖÜß".indexOf(p) >= 0) {
                latin++;
                umlaut++;
            } else if (p >= 'a' && p <= 'z' || p >= 'A' && p <= 'Z') latin++;
        }
        int total = cjk + latin;
        if (total == 0) return "mixed";
        double ratio = (double) cjk / total;
        if (ratio >= .15 && (double) latin / total >= .15) return "mixed";
        if (ratio > .3) return "zh";
        String lower = sample(text, 512).toLowerCase(Locale.ROOT);
        return umlaut > 0
                        || List.of(
                                        " der ", " die ", " das ", " und ", " ist ", " nicht ",
                                        " mit ", " auf ")
                                .stream()
                                .anyMatch(lower::contains)
                ? "de"
                : "en";
    }

    static Output split(String text, AdaptiveOptions options) {
        return split(text, options, false);
    }

    static Output split(String text, AdaptiveOptions options, boolean strictHeadingBoundary) {
        if (!options.enableParentChild()) {
            var p = single(text, Config.from(options), strictHeadingBoundary);
            return new Output(p.chunks, List.of(), p.diagnostics);
        }
        var parentConfig =
                new Config(
                        options.strategy(),
                        options.parentChunkSize(),
                        options.overlapSize(),
                        0,
                        options.separators(),
                        options.languages());
        var childConfig =
                new Config(
                        options.strategy(),
                        options.childChunkSize(),
                        options.childChunkSize() / 5,
                        options.tokenLimit(),
                        options.separators(),
                        options.languages());
        var parentPass = single(text, parentConfig, strictHeadingBoundary);
        var parents = new ArrayList<C>();
        var children = new ArrayList<C>();
        var traces = new ArrayList<ParentPass>();
        for (var parent : parentPass.chunks) {
            var sub = single(parent.content, childConfig, strictHeadingBoundary);
            traces.add(new ParentPass(parent.start, parent.end, sub.diagnostics));
            var mapped = new ArrayList<C>();
            int offset = parent.end - len(parent.content);
            for (var c : sub.chunks) {
                int start = Math.max(parent.start, offset + c.start), end = offset + c.end;
                if (end > start)
                    mapped.add(new C(c.content, mergeHeaders(parent.header, c.header), start, end));
            }
            mapped = new ArrayList<>(budget(mapped, childConfig.budget()));
            boolean retain =
                    mapped.size() > 1
                            || mapped.size() == 1 && !mapped.get(0).content.equals(parent.content);
            int index = retain ? parents.size() : -1;
            if (retain) parents.add(parent);
            for (var c : mapped) children.add(new C(c.content, c.header, c.start, c.end, index));
        }
        var d = parentPass.diagnostics;
        return new Output(
                children,
                parents,
                new Diagnostics(
                        d.selectedTier(), d.tierChain(), d.rejected(), d.profile(), traces));
    }

    static Pass single(String text, Config input, boolean strictHeadingBoundary) {
        if (text.isEmpty())
            return new Pass(List.of(), new Diagnostics("legacy", List.of(), List.of(), null));
        var cfg = input.normalized();
        Profile profile = null;
        var chain = new ArrayList<String>();
        switch (cfg.strategy == null ? "" : cfg.strategy) {
            case "heading" -> chain.add("heading");
            case "heuristic" -> chain.add("heuristic");
            case "recursive", "" -> {}
            default -> {
                profile = profile(text);
                if (profile.headingTotal() >= 3
                        && (double) profile.headingTotal() / profile.totalLines() > .005
                        && profile.dominant() > 0) chain.add("heading");
                if (profile.heuristicMarkers() >= 5
                        || profile.formFeeds() > 0
                        || profile.chapterMarkers() > 0) chain.add("heuristic");
            }
        }
        chain.add("legacy");
        var rejected = new ArrayList<Rejection>();
        List<C> chunks = List.of();
        String chosen = "legacy";
        for (String tier : chain) {
            chunks =
                    switch (tier) {
                        case "heading" ->
                                headings(
                                        text,
                                        cfg,
                                        profile == null ? profile(text) : profile,
                                        strictHeadingBoundary);
                        case "heuristic" -> heuristic(text, cfg);
                        default -> BoundarySplitter.split(text, cfg);
                    };
            chunks = budget(chunks, cfg.budget());
            chosen = tier;
            String reason = validate(chunks, len(text), cfg.size);
            if (reason == null) break;
            if (strictHeadingBoundary
                    && "heading".equals(tier)
                    && "chunk exceeds 2x target size".equals(reason)) {
                // Protected spans (code/tables/math) exceed 2x size under legacy too; keep heading
                // tier so section context_headers are preserved.
                break;
            }
            rejected.add(new Rejection(tier, reason));
        }
        if (strictHeadingBoundary) {
            chunks = splitAtHeadingBoundaries(chunks, text);
            chunks = budget(chunks, cfg.budget()).stream()
                    .filter(chunk -> !strip(chunk.content).isEmpty())
                    .toList();
        }
        return new Pass(
                chunks,
                new Diagnostics(chosen, List.copyOf(chain), List.copyOf(rejected), profile));
    }

    static class Hierarchy {
        String[] titles = new String[6];

        Hierarchy copy() {
            var h = new Hierarchy();
            h.titles = titles.clone();
            return h;
        }

        void observe(String line) {
            var m = HEADING.matcher(line);
            if (!m.matches()) return;
            int level = m.group(1).length();
            titles[level - 1] = strip(m.group(2));
            Arrays.fill(titles, level, 6, null);
        }

        String hashes() {
            var lines = new ArrayList<String>();
            for (int n = 0; n < 6; n++)
                if (titles[n] != null && !titles[n].isEmpty())
                    lines.add("#".repeat(n + 1) + " " + titles[n]);
            return String.join("\n", lines);
        }
    }

    static List<C> headings(
            String text, Config cfg, Profile profile, boolean strictHeadingBoundary) {
        int primary = profile.dominant();
        if (primary == 0) return BoundarySplitter.split(text, cfg);
        var bounds = new TreeMap<Integer, String>();
        bounds.put(0, "");
        for (var line : lines(text))
            if (line.level > 0 && line.level <= primary) bounds.put(line.start, line.text);
        if (bounds.size() <= 1) return BoundarySplitter.split(text, cfg);
        int[] points = text.codePoints().toArray();
        var starts = new ArrayList<>(bounds.keySet());
        var out = new ArrayList<C>();
        var hierarchy = new Hierarchy();
        for (int i = 0; i < starts.size(); i++) {
            int start = starts.get(i),
                    end = i + 1 < starts.size() ? starts.get(i + 1) : points.length;
            hierarchy.observe(bounds.get(start));
            String breadcrumb = hierarchy.hashes();
            var seed = hierarchy.copy();
            String body = part(points, start, end);
            var breadcrumbs = new TreeMap<Integer, String>();
            breadcrumbs.put(0, seed.hashes());
            for (var line : lines(body))
                if (line.level > primary) {
                    hierarchy.observe(line.text);
                    seed.observe(line.text);
                    breadcrumbs.put(line.start, seed.hashes());
                }
            if (end <= start) continue;
            if (len(breadcrumb) + 2 + end - start <= cfg.size) {
                out.add(new C(body, breadcrumb, start, end));
                continue;
            }
            for (var c : BoundarySplitter.split(body, cfg)) {
                var entry = breadcrumbs.floorEntry(c.start);
                out.add(
                        new C(
                                c.content,
                                entry == null ? breadcrumb : entry.getValue(),
                                start + c.start,
                                start + c.end));
            }
        }
        var merged = new ArrayList<C>();
        for (var next : out) {
            if (!merged.isEmpty()) {
                var last = merged.get(merged.size() - 1);
                String targetHeader =
                        strictHeadingBoundary ? last.header : common(last.header, next.header);
                boolean sameSection =
                        strictHeadingBoundary
                                ? !last.header.isEmpty()
                                        && ((Objects.equals(last.header, next.header)
                                                        && !startsWithHeading(next.content))
                                                || (isHeadingOnly(last.content)
                                                        && !common(last.header, next.header)
                                                                .isEmpty()))
                                : !targetHeader.isEmpty();
                if (sameSection
                        && last.end == next.start
                        && len(last.content) < Math.max(200, cfg.size / 2)
                        && len(last.content) + len(next.content) <= cfg.size) {
                    merged.set(
                            merged.size() - 1,
                            new C(last.content + next.content, targetHeader, last.start, next.end));
                    continue;
                }
            }
            merged.add(next);
        }
        return merged;
    }

    private static boolean startsWithHeading(String content) {
        if (content == null || content.isEmpty()) return false;
        int nl = content.indexOf('\n');
        String firstLine = nl >= 0 ? content.substring(0, nl) : content;
        return HEADING.matcher(firstLine).matches();
    }

    private static boolean isHeadingOnly(String content) {
        if (content == null || content.isEmpty()) return false;
        boolean sawHeading = false;
        for (String line : content.split("\n", -1)) {
            String trimmed = strip(line);
            if (trimmed.isEmpty()) continue;
            if (!HEADING.matcher(line).matches()) return false;
            sawHeading = true;
        }
        return sawHeading;
    }

    /**
     * Splits any chunk that spans across internal Markdown heading lines so sibling sections
     * never bleed into the same chunk even when fallback tiers (legacy/heuristic) are selected.
     * A leading heading-only intro (no body text yet) stays attached to its first subsection.
     */
    private static List<C> splitAtHeadingBoundaries(List<C> chunks, String text) {
        if (chunks.isEmpty() || text.isEmpty()) return chunks;
        var headingBounds = new TreeMap<Integer, String>();
        var breadcrumbs = new TreeMap<Integer, String>();
        breadcrumbs.put(0, "");
        var hierarchy = new Hierarchy();
        for (var line : lines(text)) {
            if (line.level > 0) {
                hierarchy.observe(line.text);
                String hashes = hierarchy.hashes();
                headingBounds.put(line.start, hashes);
                breadcrumbs.put(line.start, hashes);
            }
        }
        if (headingBounds.isEmpty()) return chunks;

        int[] points = text.codePoints().toArray();
        var out = new ArrayList<C>(chunks.size());
        for (int idx = 0; idx < chunks.size(); idx++) {
            var c = chunks.get(idx);
            if (c.end - c.start != len(c.content)) {
                out.add(c);
                continue;
            }
            var splits = headingBounds.subMap(c.start, false, c.end, false).keySet();
            if (splits.isEmpty()) {
                if (c.header.isEmpty()) {
                    var floor = breadcrumbs.floorEntry(c.start);
                    if (floor != null && !floor.getValue().isEmpty()) {
                        out.add(new C(c.content, floor.getValue(), c.start, c.end, c.parentIndex));
                        continue;
                    }
                }
                out.add(c);
                continue;
            }
            int segStart = c.start;
            var pointsToCut = new ArrayList<Integer>(splits);
            pointsToCut.add(c.end);
            for (int segEnd : pointsToCut) {
                if (segEnd <= segStart) continue;
                String seg = part(points, segStart, segEnd);
                if (isHeadingOnly(seg)) {
                    if (segEnd < c.end) {
                        // Keep leading heading-only prefix attached to its following section
                        continue;
                    }
                    boolean coveredByNext =
                            idx + 1 < chunks.size()
                                    && chunks.get(idx + 1).start <= segStart
                                    && chunks.get(idx + 1).end >= segEnd;
                    if (coveredByNext) {
                        // Drop trailing heading-only overlap stub; the next chunk owns this heading
                        segStart = segEnd;
                        continue;
                    }
                }
                if (!strip(seg).isEmpty()) {
                    var floor = breadcrumbs.floorEntry(segStart);
                    String hdr = floor != null && !floor.getValue().isEmpty() ? floor.getValue() : c.header;
                    out.add(new C(seg, hdr, segStart, segEnd, c.parentIndex));
                }
                segStart = segEnd;
            }
        }
        return out;
    }

    static String common(String a, String b) {
        var first = a.split("\n", -1);
        var second = b.split("\n", -1);
        var shared = new ArrayList<String>();
        for (int n = 0;
                n < Math.min(first.length, second.length) && first[n].equals(second[n]);
                n++) shared.add(first[n]);
        return String.join("\n", shared);
    }

    static List<Pattern> chapterPatterns(List<String> languages) {
        var out = new ArrayList<Pattern>();
        for (String lang : languages)
            switch (lang) {
                case "en" -> out.add(EN);
                case "de" -> out.add(DE);
                case "zh" -> out.add(ZH);
            }
        return out.isEmpty() ? List.of(DE, EN, ZH) : out;
    }

    static List<C> heuristic(String text, Config cfg) {
        int[] p = text.codePoints().toArray();
        if (p.length <= cfg.size) return BoundarySplitter.split(text, cfg);
        var bounds = new TreeSet<Integer>();
        for (int i = 0; i < p.length; i++) if (p[i] == '\f') bounds.add(i);
        boolean code = false;
        for (var line : lines(text)) {
            if (strip(line.text).startsWith("```")) {
                code = !code;
                continue;
            }
            if (code) continue;
            if (chapterPatterns(cfg.languages).stream()
                            .anyMatch(pattern -> pattern.matcher(line.text).matches())
                    || NUMBERED.matcher(line.text).matches()
                    || CAPS.matcher(line.text).matches()
                    || DIVIDER.matcher(line.text).matches()
                    || FOOTER.matcher(line.text).matches()) bounds.add(line.start);
        }
        for (int i = 0; i < p.length; i++)
            if (p[i] == '\n') {
                int end = i;
                while (end < p.length && p[end] == '\n') end++;
                if (end - i >= 3) bounds.add(end);
                i = end - 1;
            }
        var protection = protectedSpans(text);
        bounds.removeIf(pos -> protection.stream().anyMatch(s -> s.start() < pos && pos < s.end()));
        if (bounds.isEmpty()) return BoundarySplitter.split(text, cfg);
        bounds.add(0);
        bounds.add(p.length);
        var positions = new ArrayList<>(bounds);
        var result = new ArrayList<C>();
        int start = 0, end = 0;
        for (int i = 1; i < positions.size(); i++) {
            int next = positions.get(i);
            if (next - end > cfg.size) {
                append(result, p, start, end);
                for (var sub : BoundarySplitter.split(part(p, end, next), cfg))
                    result.add(new C(sub.content, "", end + sub.start, end + sub.end));
                start = end = next;
                continue;
            }
            if (next - start > cfg.size && end - start >= Math.max(50, cfg.size / 4)) {
                append(result, p, start, end);
                start = aligned(p, end, cfg.overlap, positions);
            }
            end = next;
        }
        append(result, p, start, end);
        return result;
    }

    static void append(List<C> out, int[] p, int start, int end) {
        if (end > start && !strip(part(p, start, end)).isEmpty())
            out.add(new C(part(p, start, end), "", start, end));
    }

    static int aligned(int[] p, int end, int overlap, List<Integer> bounds) {
        if (overlap <= 0) return end;
        int target = Math.max(0, end - overlap), window = Math.max(0, end - 2 * overlap), best = -1;
        for (int b : bounds) if (b >= window && b < end && b > best) best = b;
        if (best >= 0) return best;
        for (int i = target; i > window && i < p.length; i--) if (p[i] == '\n') return i + 1;
        return target;
    }

    static List<C> budget(List<C> chunks, int cap) {
        if (cap <= 0) return chunks;
        var out = new ArrayList<C>();
        for (var c : chunks) {
            int[] content = c.content.codePoints().toArray();
            String header = c.header;
            int overhead = header.isEmpty() ? 0 : len(header) + 2,
                    span = c.end - c.start,
                    prefix = span <= 0 ? content.length : Math.max(0, content.length - span);
            if (overhead + content.length <= cap) {
                out.add(c);
                continue;
            }
            boolean keep = prefix > 0;
            if (overhead + prefix >= cap) {
                header = "";
                overhead = 0;
            }
            if (overhead + prefix >= cap) keep = false;
            int bodyBudget = cap - overhead - (keep ? prefix : 0);
            if (bodyBudget <= 0) {
                header = "";
                bodyBudget = cap;
                if (keep) {
                    bodyBudget -= prefix;
                    if (bodyBudget <= 0) {
                        keep = false;
                        bodyBudget = cap;
                    }
                }
            }
            int[] body = Arrays.copyOfRange(content, prefix, content.length);
            String synthetic = keep ? part(content, 0, prefix) : "";
            for (int offset = 0; offset < body.length; ) {
                int end = splitEnd(body, offset, bodyBudget);
                out.add(
                        new C(
                                (offset == 0 ? synthetic : "") + part(body, offset, end),
                                header,
                                c.start + offset,
                                c.start + end,
                                c.parentIndex));
                offset = end;
            }
        }
        return out;
    }

    static String validate(List<C> chunks, int total, int size) {
        if (chunks.isEmpty()) return "no chunks produced";
        if (chunks.size() == 1 && total > 2 * size) return "single chunk for large document";
        int max = 0, tiny = 0;
        for (int i = 0; i < chunks.size(); i++) {
            int n = len(chunks.get(i).content);
            max = Math.max(max, n);
            if (i + 1 < chunks.size() && n < 50) tiny++;
        }
        if (tiny > chunks.size() / 4 && tiny > 2) return "too many tiny chunks";
        if (max < size / 4 && total > size) return "all chunks far below target size";
        if (max > 2 * size && size > 0) return "chunk exceeds 2x target size";
        return null;
    }
}
