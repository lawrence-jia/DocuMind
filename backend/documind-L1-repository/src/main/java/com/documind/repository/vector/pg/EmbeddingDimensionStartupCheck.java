package com.documind.repository.vector.pg;

import com.documind.repository.embedding.EmbeddingModelRegistry;
import com.documind.repository.vector.config.RagVectorProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "rag.vector.type", havingValue = "pg", matchIfMissing = true)
public class EmbeddingDimensionStartupCheck implements ApplicationRunner {
    private final RagVectorProperties vectors;
    private final EmbeddingModelRegistry models;
    private final PgVectorStoreAdmin store;

    @Override
    public void run(ApplicationArguments args) {
        if (vectors.getDimension() != 768) {
            throw new IllegalStateException("Embedding 向量维度必须为 768，请检查 rag.vector.dimension");
        }
        models.resolve(null);
        store.requirePhysicalDimension(768);
    }
}
