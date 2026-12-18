package com.documind.rag.prompt;

import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.EvidenceSnapshot.Passage;
import com.documind.rag.retrieval.RagEvidence;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** One question, one input budget. Only this builder selects text from raw retrieval hits. */
public record EvidenceBuilder(RagChatProperties properties, String question, int byteBudget) {
    private static final int MIN_FAIR_SHARE_THRESHOLD = 200;
    private static final int MAX_FAIR_SHARE_FLOOR = 400;
    private static final int MIN_EXTRACTIVE_BUDGET = 32;
    private static final Pattern EN_TOKEN = Pattern.compile("[a-z0-9_.-]{2,}");

    public EvidenceSnapshot build(List<RagEvidence> candidates, Map<RagEvidence, String> quotes) {
        var items = candidates.stream().filter(e -> e.content() != null && !e.content().isBlank()).toList();
        int chars = properties.getMaxContextChars();
        int initialChars = chars;
        int tokens = properties.getEvidenceTokens();
        int bytes = byteBudget;
        int total = items.stream().mapToInt(e -> length(e.content())).sum();
        int floor = chars >= MIN_FAIR_SHARE_THRESHOLD && total > chars
                ? Math.min(MAX_FAIR_SHARE_FLOOR, chars / items.size()) : 0;
        var passages = new ArrayList<Passage>();
        for (int i = 0; i < items.size() && chars > 0 && tokens > 0 && bytes > 0; i++) {
            var item = items.get(i);
            int later = items.size() - i - 1;
            int cap = chars - floor * later;
            if (properties.isTwoTierRenderingEnabled() && i >= properties.getTwoTierRawSlots()) {
                cap = Math.min(cap, properties.getTwoTierSummaryMaxChars());
            }
            int tokenCap = tokens - Math.min(128, tokens / (later + 1)) * later;
            // An explicit READ selection must be an exact, contiguous slice of this source.
            String quote = quotes.get(item);
            var passage = fit(passages.size() + 1, item, quote, cap, tokenCap, bytes);
            if (passage == null) continue;
            passages.add(passage);
            String text = passage.citation().snippet();
            chars -= length(text);
            tokens -= estimatedTokens(text);
            bytes -= passage.context().getBytes(StandardCharsets.UTF_8).length;
        }
        if (properties.isChronologicalReorderEnabled()
                && passages.stream().filter(p -> p.citation().effectiveFrom() != null).count() >= 2) {
            passages.sort(Comparator.comparing(p -> p.citation().effectiveFrom(), Comparator.nullsLast(Comparator.naturalOrder())));
            for (int i = 0; i < passages.size(); i++) {
                var entry = passages.get(i);
                if (entry.citation().index() != i + 1) {
                    passages.set(i, passage(i + 1, entry.source(), entry.citation().snippet()));
                }
            }
        }
        return new EvidenceSnapshot(passages, initialChars - chars < total);
    }

    private Passage fit(int index, RagEvidence item, String quote, int cap, int tokens, int bytes) {
        if (quote != null) {
            if (quote.isBlank() || length(quote) > cap || !item.content().contains(quote)) return null;
            return fit(index, item, quote, tokens, bytes);
        }
        int high = Math.min(cap, length(item.content()));
        int low = 1;
        Passage best = null;
        // Most passages fit in one attempt. Search for a smaller window only when needed.
        int size = high;
        while (low <= high) {
            String text = extractRelevantSnippet(question, item.content(), size);
            var candidate = fit(index, item, text, tokens, bytes);
            if (candidate != null) {
                best = candidate;
                low = size + 1;
            } else {
                high = size - 1;
            }
            size = (low + high) >>> 1;
        }
        return best;
    }

    private static Passage fit(int index, RagEvidence item, String text, int tokens, int bytes) {
        if (estimatedTokens(text) > tokens) return null;
        var result = passage(index, item, text);
        return result.context().getBytes(StandardCharsets.UTF_8).length <= bytes ? result : null;
    }

    private static int length(String text) {
        return text.codePointCount(0, text.length());
    }

    private static Passage passage(int index, RagEvidence source, String text) {
        var citation = citation(index, source, text);
        return new Passage(source, citation, context(citation));
    }

    private static String context(RagCitation c) {
        var out = new StringBuilder();
        out.append("<context id=\"来源")
                .append(c.index())
                .append("\" doc=\"")
                .append(escapeXmlAttr(c.docName()))
                .append("\" type=\"")
                .append(escapeXmlAttr(c.fileType())).append('"');
        appendAttribute(out, "published_parse_version", c.publishedParseVersion());
        appendAttribute(out, "authority_tier", c.authorityTier());
        appendAttribute(out, "version_label", c.versionLabel());
        appendAttribute(out, "effective_from", c.effectiveFrom());
        appendAttribute(out, "effective_to", c.effectiveTo());
        out.append(">\n")
                .append(escapeXmlText(c.snippet()))
                .append("\n</context>\n");
        return out.toString();
    }

    private static void appendAttribute(StringBuilder out, String name, Object value) {
        if (value != null) out.append(' ').append(name).append("=\"")
                .append(escapeXmlAttr(value.toString())).append('"');
    }

    private static String escapeXmlAttr(String value) {
        if (value == null) return "";
        return escapeXmlText(value).replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static String escapeXmlText(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static RagCitation citation(int index, RagEvidence evidence, String snippet) {
        var vector = (RagEvidence.Vector) evidence;
        var hit = vector.hit();
        return new RagCitation(index, hit.kbId(), hit.docId(), hit.chunkId(), snippet, hit.distance(),
                hit.docName(), hit.fileType(), hit.sourceType(), hit.chunkId(), hit.sourceLocators(), hit.matchedChunkIds(),
                hit.contextChunkIds(), hit.publishedParseVersion(), hit.authorityTier(), hit.versionLabel(),
                hit.effectiveFrom(), hit.effectiveTo());
    }

    private static int estimatedTokens(String text) {
        int units = 0;
        for (int i = 0; i < text.length(); i++) units += text.charAt(i) < 128 ? 1 : 3;
        return (units + 2) / 3;
    }

    /**
     * Extracts a query-relevant window when {@code content} exceeds {@code maxCodePoints},
     * preserving the leading section header if the best-matching segment lies later in the chunk.
     */
    private static String extractRelevantSnippet(String question, String content, int maxCodePoints) {
        if (content == null || content.isEmpty() || maxCodePoints <= 0) return "";
        int totalCp = content.codePointCount(0, content.length());
        if (totalCp <= maxCodePoints) return content;
        if (maxCodePoints < MIN_EXTRACTIVE_BUDGET) {
            return content.substring(0, content.offsetByCodePoints(0, maxCodePoints));
        }
        var tokens = queryTokens(question);
        var segments = splitSegments(content);
        if (segments.isEmpty()) {
            return content.substring(0, content.offsetByCodePoints(0, maxCodePoints));
        }

        int bestIdx = 0;
        int bestScore = 0;
        for (int i = 0; i < segments.size(); i++) {
            int score = scoreSegment(segments.get(i).text(), tokens);
            if (score > bestScore) {
                bestScore = score;
                bestIdx = i;
            }
        }

        if (bestScore == 0 || segments.get(bestIdx).endCp() <= maxCodePoints) {
            int boundary = boundaryPrefixEndCp(segments, maxCodePoints);
            if (boundary >= maxCodePoints / 2) {
                return content.substring(0, content.offsetByCodePoints(0, boundary));
            }
            return content.substring(0, content.offsetByCodePoints(0, maxCodePoints));
        }

        String headerPrefix = "";
        int firstNl = content.indexOf('\n');
        if (firstNl > 0) {
            String firstLine = content.substring(0, firstNl).strip();
            int firstLineCp = firstLine.codePointCount(0, firstLine.length());
            if ((firstLine.startsWith("#") || firstLineCp <= 80) && maxCodePoints >= 120 && firstLineCp + 6 < maxCodePoints / 2) {
                headerPrefix = firstLine + "\n...\n";
            }
        }
        int headerCp = headerPrefix.codePointCount(0, headerPrefix.length());
        int windowBudget = maxCodePoints - headerCp;

        int left = bestIdx;
        int right = bestIdx;
        int winStartCp = segments.get(bestIdx).startCp();
        int winEndCp = segments.get(bestIdx).endCp();
        while (winEndCp - winStartCp < windowBudget) {
            boolean expanded = false;
            if (left > 0) {
                int candStart = segments.get(left - 1).startCp();
                if (winEndCp - candStart <= windowBudget - 3) {
                    left--;
                    winStartCp = candStart;
                    expanded = true;
                }
            }
            if (right + 1 < segments.size()) {
                int candEnd = segments.get(right + 1).endCp();
                if (candEnd - winStartCp <= windowBudget - 3) {
                    right++;
                    winEndCp = candEnd;
                    expanded = true;
                }
            }
            if (!expanded) break;
        }

        int availableWindowCp = Math.max(1, windowBudget - (winEndCp < totalCp ? 3 : 0));
        if (winEndCp - winStartCp > availableWindowCp) {
            winEndCp = winStartCp + availableWindowCp;
        }
        String body = content.substring(
                content.offsetByCodePoints(0, winStartCp),
                content.offsetByCodePoints(0, winEndCp));
        String lead = headerPrefix.isEmpty() && winStartCp > 0 && body.codePointCount(0, body.length()) + 3 <= windowBudget
                ? "..."
                : headerPrefix;
        String suffix = winEndCp < totalCp ? "..." : "";
        String combined = lead + body + suffix;
        int combinedCp = combined.codePointCount(0, combined.length());
        if (combinedCp > maxCodePoints) {
            combined = combined.substring(0, combined.offsetByCodePoints(0, maxCodePoints));
        }
        return combined;
    }

    private static int boundaryPrefixEndCp(List<Segment> segments, int maxCodePoints) {
        int end = 0;
        for (var seg : segments) {
            if (seg.endCp() <= maxCodePoints) end = seg.endCp();
            else break;
        }
        return end;
    }

    private static Map<String, Integer> queryTokens(String question) {
        var weights = new LinkedHashMap<String, Integer>();
        if (question == null || question.isBlank()) return weights;
        String lower = question.toLowerCase(Locale.ROOT);
        var m = EN_TOKEN.matcher(lower);
        while (m.find()) {
            String tok = m.group();
            weights.putIfAbsent(tok, tok.length());
        }
        var cjk = new StringBuilder();
        for (int i = 0; i < lower.length(); ) {
            int cp = lower.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
                cjk.appendCodePoint(cp);
            } else if (cjk.length() > 0) {
                addCjkBigrams(cjk.toString(), weights);
                cjk.setLength(0);
            }
        }
        if (cjk.length() > 0) addCjkBigrams(cjk.toString(), weights);
        return weights;
    }

    private static void addCjkBigrams(String run, Map<String, Integer> weights) {
        int len = run.codePointCount(0, run.length());
        if (len == 1) {
            weights.putIfAbsent(run, 1);
            return;
        }
        for (int i = 0; i < len - 1; i++) {
            String bg = run.substring(run.offsetByCodePoints(0, i), run.offsetByCodePoints(0, i + 2));
            weights.putIfAbsent(bg, 3);
        }
    }

    private static int scoreSegment(String text, Map<String, Integer> tokens) {
        if (tokens.isEmpty() || text.isBlank()) return 0;
        String lower = text.toLowerCase(Locale.ROOT);
        int score = 0;
        for (var entry : tokens.entrySet()) {
            if (lower.contains(entry.getKey())) score += entry.getValue();
        }
        return score;
    }

    private record Segment(int startCp, int endCp, String text) { }

    private static List<Segment> splitSegments(String content) {
        var out = new ArrayList<Segment>();
        int startChar = 0;
        int startCp = 0;
        int curCp = 0;
        for (int i = 0; i < content.length(); ) {
            int cp = content.codePointAt(i);
            int charLen = Character.charCount(cp);
            boolean boundary = cp == '\n' || cp == '。' || cp == '！' || cp == '？';
            if (!boundary && (cp == '.' || cp == '!' || cp == '?')) {
                int nextIdx = i + charLen;
                if (nextIdx >= content.length() || Character.isWhitespace(content.codePointAt(nextIdx))) {
                    boundary = true;
                }
            }
            i += charLen;
            curCp++;
            if (boundary) {
                if (curCp > startCp) {
                    out.add(new Segment(startCp, curCp, content.substring(startChar, i)));
                }
                startChar = i;
                startCp = curCp;
            }
        }
        if (curCp > startCp) {
            out.add(new Segment(startCp, curCp, content.substring(startChar)));
        }
        return out;
    }
}
