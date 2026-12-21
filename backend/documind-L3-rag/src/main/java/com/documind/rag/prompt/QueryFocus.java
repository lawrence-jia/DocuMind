package com.documind.rag.prompt;

import java.util.*;
import java.util.regex.Pattern;

/** Bounded, request-local features for matching a subquery without another inference call. */
public final class QueryFocus {
    // Exact phrases only. Don't concatenate tokens across a line break or match a substring of a longer ID.
    private static final Pattern ANCHOR = Pattern.compile(
            "(?<![\\p{IsLatin}\\d_])(?:\\p{Lu}[\\p{IsLatin}’'-]{1,30}(?:[ \\t]+\\p{Lu}[\\p{IsLatin}’'-]{1,30}){1,3}"
            + "|[a-zA-Z][a-zA-Z0-9]{1,24}(?:[_-][a-zA-Z0-9]{1,24}){1,4})(?![\\p{IsLatin}\\d_])"
            + "|[《“][\\p{IsHan}\\p{IsLatin}\\d· ]{3,40}[》”]");

    private static final Pattern LEADING_VERB = Pattern.compile("^(?:Find|List|Show|Compare|Does|Did|Is|Are|What|Where|Which|Who|When|How) ");

    public static Set<String> anchors(String text) {
        var result = new LinkedHashSet<String>();
        if (text == null || text.isBlank()) return result;
        var matcher = ANCHOR.matcher(text);
        while (result.size() < 32 && matcher.find()) {
            String phrase = LEADING_VERB.matcher(matcher.group()).replaceFirst("");
            if (phrase.endsWith("'s") || phrase.endsWith("’s")) phrase = phrase.substring(0, phrase.length() - 2);
            if (phrase.length() <= 72) result.add(phrase);
        }
        return result;
    }

    private static final Set<String> COMMON = Set.of(
            "the", "and", "for", "with", "from", "that", "this", "what", "when", "where",
            "which", "who", "how", "why", "are", "was", "were", "does", "did", "have", "has",
            "had", "into", "about", "between", "under", "over", "after", "before", "during",
            "also", "their", "there", "would", "could", "again", "什么", "如何", "哪些", "是否");
    private final Map<String, Integer> weights = new LinkedHashMap<>();
    private final int total;
    private final String repeatKey;
    private final List<String> phrases;

    public QueryFocus(String query) {
        phrases = anchors(query).stream().map(s -> s.toLowerCase(Locale.ROOT)).limit(8).toList();
        // Lexical scoring can drop stop words, but search gating must retain order, dates, units and digits.
        repeatKey = Objects.toString(query, "").strip().toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ").replaceFirst("[?？]+$", "").replaceFirst(" again$", "").strip();
        for (var entry : EvidenceBuilder.queryTokens(query).entrySet()) {
            String term = entry.getKey().replaceAll("^[._-]+|[._-]+$", "");
            if (term.length() < 2 || COMMON.contains(term)) continue;
            weights.putIfAbsent(term, Math.min(12, entry.getValue()));
            if (weights.size() == 64) break;
        }
        total = weights.values().stream().mapToInt(Integer::intValue).sum();
    }

    /** Only a substantially repeated query with no new terms can be considered for early stopping. */
    public boolean repeats(QueryFocus earlier) {
        return total > 0 && repeatKey.equals(earlier.repeatKey);
    }

    public double coverage(String content) {
        if (total == 0 || content == null || content.isBlank()) return 0;
        String lower = content.toLowerCase(Locale.ROOT);
        int matched = 0;
        for (var e : weights.entrySet()) {
            String term = e.getKey();
            if (containsTerm(lower, term)) matched += e.getValue();
        }
        return (double) matched / total;
    }

    /**
     * Select complementary evidence without changing its source IDs. Weights are local to this lookup.
     * Give exact phrases a separate vote and discount terms already covered by higher-ranked sources.
     * The incoming order breaks ties, including pools with no lexical matches.
     */
    public List<Integer> complementary(List<String> bodies, Collection<Integer> included, int limit) {
        int size = bodies.size();
        var chosen = new BitSet(size);
        included.forEach(chosen::set);
        var features = new LinkedHashMap<>(weights);
        for (String phrase : phrases) features.merge(phrase, Math.min(32, 2 * phrase.length()), Math::max);
        var terms = new ArrayList<>(features.keySet());
        var hits = new BitSet[size];
        var counts = new int[terms.size()];
        var seen = new BitSet(terms.size());
        for (int i = 0; i < size; i++) {
            hits[i] = new BitSet(terms.size());
            var text = Objects.toString(bodies.get(i), "").toLowerCase(Locale.ROOT);
            for (int t = 0; t < terms.size(); t++) {
                if (!containsTerm(text, terms.get(t))) continue;
                hits[i].set(t);
                counts[t]++;
            }
            if (chosen.get(i)) seen.or(hits[i]);
        }
        double[] value = new double[terms.size()];
        for (int t = 0; t < terms.size(); t++) {
            value[t] = features.get(terms.get(t)) * Math.log1p((size + 1.0) / (counts[t] + 1));
        }
        var result = new ArrayList<Integer>();
        while (result.size() < limit && chosen.cardinality() < size) {
            int best = -1;
            double top = -1;
            for (int i = chosen.nextClearBit(0); i < size; i = chosen.nextClearBit(i + 1)) {
                double score = 0;
                for (int t = hits[i].nextSetBit(0); t >= 0; t = hits[i].nextSetBit(t + 1)) {
                    score += value[t] * (seen.get(t) ? .25 : 1);
                }
                if (score > top) {
                    best = i;
                    top = score;
                }
            }
            if (best < 0 || top <= 0) break;
            chosen.set(best);
            seen.or(hits[best]);
            result.add(best);
        }
        return result;
    }

    private static boolean containsTerm(String text, String term) {
        if (Character.UnicodeScript.of(term.codePointAt(0)) == Character.UnicodeScript.HAN)
            return text.contains(term);
        for (int start = text.indexOf(term); start >= 0; start = text.indexOf(term, start + 1)) {
            int end = start + term.length();
            if ((start == 0 || !word(text.codePointBefore(start))) &&
                    (end == text.length() || !word(text.codePointAt(end)))) return true;
        }
        return false;
    }

    private static boolean word(int cp) {
        return cp == '_' || Character.isLetterOrDigit(cp) && Character.UnicodeScript.of(cp) != Character.UnicodeScript.HAN;
    }
}
