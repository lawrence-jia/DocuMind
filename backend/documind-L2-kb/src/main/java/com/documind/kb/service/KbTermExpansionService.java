package com.documind.kb.service;

import java.util.Map;

/**
 * L2 boundary for Table 1 ({@code t_kb_term_embedding}) high-threshold vocabulary term vector
 * expansion.
 */
public interface KbTermExpansionService {

    /**
     * Expands eligible query terms using high-threshold cosine similarity over the KB's indexed
     * vocabulary table.
     *
     * @param collectionName knowledge base collection name
     * @param embeddingModel embedding model id configured on the KB
     * @param question user query text
     * @param minSimilarity minimum cosine similarity threshold (e.g. 0.85)
     * @param maxExpansions maximum total expanded terms to return
     * @return map of {@code expandedTerm -> discountedWeight} (strictly below 1.0)
     */
    default Map<String, Double> expandQueryTerms(
            String collectionName,
            String embeddingModel,
            String question,
            double minSimilarity,
            int maxExpansions) {
        return Map.of();
    }
}
