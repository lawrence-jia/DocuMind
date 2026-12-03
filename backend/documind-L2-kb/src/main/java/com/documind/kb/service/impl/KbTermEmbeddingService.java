package com.documind.kb.service.impl;

import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeChunkDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KbTermEmbeddingMapper;
import com.documind.kb.service.KbTermExpansionService;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.vector.config.RagVectorProperties;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * Automates Table 1 ({@code t_kb_term_embedding}): incremental vocabulary vector indexing during
 * document ingestion and high-threshold discounted term expansion during lexical retrieval.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbTermEmbeddingService implements KbTermExpansionService {
    private static final int EMBED_BATCH_SIZE = 64;
    private static final int MAX_EXPANSIONS_PER_TERM = 2;
    private static final double WEIGHT_DISCOUNT = 0.45;
    private static final java.util.concurrent.ExecutorService TERM_SEARCH_EXECUTOR =
            java.util.concurrent.Executors.newFixedThreadPool(
                    4,
                    r -> {
                        Thread t = new Thread(r, "sag2-term-vec-search");
                        t.setDaemon(true);
                        return t;
                    });

    private final KbTermEmbeddingMapper termEmbeddings;
    private final EmbeddingService embeddingService;
    private final RagVectorProperties vectorProperties;

    /**
     * Incrementally indexes unique high-value vocabulary terms from a newly published document.
     * Existing terms only increment {@code doc_freq}; only newly unseen terms call the embedding
     * model.
     */
    public int indexDocumentTerms(
            KnowledgeDocumentDO doc, KnowledgeBaseDO kb, List<KnowledgeChunkDO> chunks) {
        if (doc == null
                || kb == null
                || kb.getEmbeddingModel() == null
                || kb.getEmbeddingModel().isBlank()
                || kb.getCollectionName() == null
                || kb.getCollectionName().isBlank()
                || chunks == null
                || chunks.isEmpty()) {
            return 0;
        }
        List<String> chunkTexts =
                chunks.stream()
                        .filter(c -> c != null && !"parent_text".equals(c.getChunkType()))
                        .map(KnowledgeChunkDO::getContent)
                        .filter(text -> text != null && !text.isBlank())
                        .toList();
        List<String> extracted =
                KbTermVocabularyExtractor.extractDocumentTerms(doc.getDocName(), chunkTexts);
        if (extracted.isEmpty()) {
            return 0;
        }

        List<String> existing = termEmbeddings.findExistingTerms(kb.getId(), extracted);
        var existingSet = new HashSet<String>(existing == null ? List.of() : existing);
        if (!existingSet.isEmpty()) {
            termEmbeddings.incrementDocFreq(kb.getId(), List.copyOf(existingSet));
        }

        var unseen = new ArrayList<String>();
        for (String term : extracted) {
            if (!existingSet.contains(term)) {
                unseen.add(term);
            }
        }
        if (unseen.isEmpty()) {
            return 0;
        }

        int indexed = 0;
        int expectedDim = vectorProperties.getDimension();
        for (int offset = 0; offset < unseen.size(); offset += EMBED_BATCH_SIZE) {
            List<String> batch =
                    unseen.subList(offset, Math.min(unseen.size(), offset + EMBED_BATCH_SIZE));
            List<List<Float>> vectors = embeddingService.embedBatch(batch, kb.getEmbeddingModel());
            if (vectors == null || vectors.size() != batch.size()) {
                log.warn(
                        "Term embedding batch size mismatch for doc {}: expected {}, got {}",
                        doc.getId(),
                        batch.size(),
                        vectors == null ? 0 : vectors.size());
                continue;
            }
            for (int i = 0; i < batch.size(); i++) {
                String literal = formatVector(vectors.get(i), expectedDim);
                if (literal == null) {
                    continue;
                }
                termEmbeddings.upsertTerm(
                        kb.getId(), kb.getCollectionName(), batch.get(i), 1, literal);
                indexed++;
            }
        }
        return indexed;
    }

    @Override
    public Map<String, Double> expandQueryTerms(
            String collectionName,
            String embeddingModel,
            String question,
            double minSimilarity,
            int maxExpansions) {
        if (collectionName == null
                || collectionName.isBlank()
                || embeddingModel == null
                || embeddingModel.isBlank()
                || question == null
                || question.isBlank()
                || maxExpansions < 1) {
            return Map.of();
        }
        List<String> eligible = KbTermVocabularyExtractor.extractEligibleQueryTerms(question);
        if (eligible.isEmpty()) {
            return Map.of();
        }
        List<List<Float>> vectors = embeddingService.embedBatch(eligible, embeddingModel);
        if (vectors == null || vectors.size() != eligible.size()) {
            return Map.of();
        }

        double clampedMinSim = Math.max(0.5, Math.min(0.99, minSimilarity));
        double maxDistance = 1.0 - clampedMinSim;
        int expectedDim = vectorProperties.getDimension();
        var originalTerms = new HashSet<>(eligible);
        var expanded = new LinkedHashMap<String, Double>();

        var futures = new ArrayList<java.util.concurrent.CompletableFuture<List<KbTermEmbeddingMapper.SimilarTerm>>>(eligible.size());
        for (int i = 0; i < eligible.size(); i++) {
            String queryTerm = eligible.get(i);
            String literal = formatVector(vectors.get(i), expectedDim);
            if (literal == null) {
                continue;
            }
            futures.add(
                    java.util.concurrent.CompletableFuture.supplyAsync(
                            () -> {
                                var rows =
                                        termEmbeddings.searchSimilarTerms(
                                                collectionName,
                                                literal,
                                                maxDistance,
                                                queryTerm,
                                                MAX_EXPANSIONS_PER_TERM);
                                return rows == null ? List.of() : rows;
                            },
                            TERM_SEARCH_EXECUTOR));
        }

        for (var future : futures) {
            if (expanded.size() >= maxExpansions) {
                continue;
            }
            for (var neighbor : future.join()) {
                if (neighbor == null
                        || neighbor.term() == null
                        || neighbor.term().isBlank()
                        || originalTerms.contains(neighbor.term())
                        || neighbor.similarity() < clampedMinSim) {
                    continue;
                }
                double discountedWeight = Math.min(0.49, neighbor.similarity() * WEIGHT_DISCOUNT);
                expanded.merge(neighbor.term(), discountedWeight, Math::max);
                if (expanded.size() >= maxExpansions) {
                    break;
                }
            }
        }
        return expanded;
    }

    static String formatVector(List<Float> values, int expectedDim) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        if (expectedDim > 0 && values.size() != expectedDim) {
            return null;
        }
        var joiner = new StringJoiner(",", "[", "]");
        boolean nonZero = false;
        for (Float value : values) {
            if (value == null || !Float.isFinite(value)) {
                return null;
            }
            if (value != 0.0f) {
                nonZero = true;
            }
            joiner.add(Float.toString(value));
        }
        return nonZero ? joiner.toString() : null;
    }
}
