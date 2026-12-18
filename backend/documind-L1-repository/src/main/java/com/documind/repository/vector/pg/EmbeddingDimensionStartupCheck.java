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
        models.resolve(null);
        store.requirePhysicalDimension(vectors.getDimension());
    }
}
