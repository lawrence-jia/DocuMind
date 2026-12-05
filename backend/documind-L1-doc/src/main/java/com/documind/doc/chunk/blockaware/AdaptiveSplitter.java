package com.documind.doc.chunk.blockaware;

import static com.documind.doc.chunk.blockaware.DocumentChunkingService.*;

import com.documind.doc.parser.*;

import java.util.*;

/** Java port of WeKnora profiler/strategy/heading/heuristic/budget semantics. No model calls. */
public final class AdaptiveSplitter {
    public record Profile(
            int totalChars,
            int totalLines,
            double avgLineLength,
            double stdLineLength,
            Map<Integer, Integer> headingCounts,
            int headingTotal,
            int numberedSections,
            int chapterMarkers,
            int allCapsLines,
            int formFeeds,
            int visualSeparators,
            int blankBreaks,
            boolean hasTables,
            boolean hasCode,
            double codeRatio,
            String language) {
        int dominant() {
            for (int n = 1; n <= 6; n++) if (headingCounts.getOrDefault(n, 0) >= 3) return n;
            for (int n = 6; n >= 1; n--) if (headingCounts.getOrDefault(n, 0) > 0) return n;
            return 0;
        }

        int heuristicMarkers() {
            return numberedSections + chapterMarkers + allCapsLines + formFeeds + visualSeparators;
        }
    }

    public record Rejection(String tier, String reason) {}

    public record ParentPass(int start, int end, Diagnostics analysis) {}

    public record Diagnostics(
            String selectedTier,
            List<String> tierChain,
            List<Rejection> rejected,
            Profile profile,
            List<ParentPass> childPasses) {
        public Diagnostics(
                String selectedTier,
                List<String> tierChain,
                List<Rejection> rejected,
                Profile profile) {
            this(selectedTier, tierChain, rejected, profile, List.of());
        }
    }

    public DocumentChunkingService.Result split(
            DocumentExtraction document, AdaptiveOptions options) {
        return split(document, options, false);
    }

    public DocumentChunkingService.Result split(
            DocumentExtraction document, AdaptiveOptions options, boolean strictHeadingBoundary) {
        if (WeKnoraSplitter.strip(document.markdown()).isEmpty())
            return new Result(
                    document,
                    List.of(),
                    List.of(),
                    new Diagnostics("legacy", List.of(), List.of(), null));
        var output = WeKnoraSplitter.split(document.markdown(), options, strictHeadingBoundary);
        int[] source = document.markdown().codePoints().toArray();
        return new DocumentChunkingService.Result(
                document,
                output.children().stream().map(c -> adapt(source, c)).toList(),
                output.parents().stream().map(c -> adapt(source, c)).toList(),
                output.diagnostics());
    }

    private Slice adapt(int[] source, WeKnoraSplitter.C c) {
        if (c.start() < 0 || c.end() > source.length || c.end() <= c.start())
            throw new IllegalStateException("切分器返回无效来源区间");
        String raw = new String(source, c.start(), c.end() - c.start());
        return new Slice(
                raw,
                c.start(),
                c.end(),
                c.header(),
                c.parentIndex(),
                raw.equals(c.content()) ? "" : c.content());
    }

    public static String indexBody(String content, String header) {
        String body = WeKnoraSplitter.strip(content);
        return header == null || header.isEmpty() ? body : header + "\n\n" + body;
    }

    public static String validate(String source, List<Slice> chunks, int size) {
        int[] p = source.codePoints().toArray();
        for (var c : chunks)
            if (c.start() < 0
                    || c.end() > p.length
                    || c.end() <= c.start()
                    || !c.content().equals(new String(p, c.start(), c.end() - c.start())))
                return "source range mismatch";
        return WeKnoraSplitter.validate(
                chunks.stream()
                        .map(
                                c ->
                                        new WeKnoraSplitter.C(
                                                c.contextBody().isEmpty()
                                                        ? c.content()
                                                        : c.contextBody(),
                                                c.contextHeader(),
                                                c.start(),
                                                c.end()))
                        .toList(),
                p.length,
                size);
    }

    static String mergeHeaders(String parent, String child) {
        if (parent.isEmpty()) return child;
        if (child.isEmpty()) return parent;
        var a = parent.split("\n", -1);
        var b = new ArrayList<>(List.of(child.split("\n", -1)));
        if (WeKnoraSplitter.strip(a[a.length - 1]).equals(WeKnoraSplitter.strip(b.get(0))))
            b.remove(0);
        return b.isEmpty() ? parent : parent + "\n" + String.join("\n", b);
    }
}
