package com.documind.doc.parser;

import java.util.*;

/** Java adaptation of WeKnora internal/sourceloc/assign.go; offsets are Unicode code points. */
public final class SourceIndex {
    private final int[] text;
    private final List<DocumentExtraction.SourceBlock> blocks;
    private final int[] maxEnd;

    public SourceIndex(DocumentExtraction document) {
        text = document.markdown().codePoints().toArray();
        blocks =
                document.sourceBlocks().stream()
                        .sorted(Comparator.comparingInt(DocumentExtraction.SourceBlock::start))
                        .toList();
        maxEnd = new int[blocks.size()];
        for (int n = 0; n < blocks.size(); n++)
            maxEnd[n] = Math.max(blocks.get(n).end(), n == 0 ? 0 : maxEnd[n - 1]);
    }

    public List<Map<String, Object>> locators(int start, int end) {
        start = Math.max(0, start);
        end = Math.min(text.length, end);
        if (end <= start) return List.of();
        var result = new ArrayList<Map<String, Object>>();
        int covered = start;
        boolean partial = false;
        int low = 0, high = maxEnd.length;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (maxEnd[middle] > start) high = middle;
            else low = middle + 1;
        }
        for (int n = low; n < blocks.size(); n++) {
            var block = blocks.get(n);
            if (block.start() >= end) break;
            int lo = Math.max(start, block.start()), hi = Math.min(end, block.end());
            if (hi <= lo) continue;
            if (lo > covered && meaningful(covered, lo)) partial = true;
            covered = Math.max(covered, hi);
            var locator = new LinkedHashMap<>(block.locator());
            locator.put("quote", new String(text, lo, hi - lo).strip());
            if (!result.contains(locator)) result.add(locator);
        }
        if (covered < end && meaningful(covered, end)) partial = true;
        if (partial) for (var locator : result) locator.put("partial", true);
        return List.copyOf(result);
    }

    private boolean meaningful(int start, int end) {
        return !new String(text, start, end - start).replaceAll("[\\s#*`|_]+", "").isBlank();
    }
}
