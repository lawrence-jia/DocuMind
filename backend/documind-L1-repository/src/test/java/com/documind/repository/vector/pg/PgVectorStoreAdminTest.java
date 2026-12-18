package com.documind.repository.vector.pg;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.documind.repository.vector.config.RagVectorProperties;
import com.documind.repository.vector.model.VectorSpaceId;

import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Result;
import org.jooq.ResultQuery;
import org.junit.jupiter.api.Test;

import java.util.List;

class PgVectorStoreAdminTest {

    @Test
    @SuppressWarnings("unchecked")
    void recognizesBaselineHnswIndexRegardlessOfName() {
        var dsl = mock(DSLContext.class);
        var attrResult = mock(Result.class);
        when(attrResult.into(String.class)).thenReturn(List.of("vector(1024)", "vector(1024)"));
        when(dsl.fetch(contains("pg_attribute"))).thenReturn(attrResult);
        var rq = mock(ResultQuery.class);
        when(rq.fetchOne(0, Boolean.class)).thenReturn(true);
        when(dsl.resultQuery(argThat((String sql) -> sql != null
                        && sql.contains("am.amname='hnsw'")
                        && sql.contains("a.attname='embedding'")
                        && !sql.contains("idx_kv_embedding_hnsw"))))
                .thenReturn(rq);

        var props = new RagVectorProperties();
        props.setDimension(1024);
        var admin = new PgVectorStoreAdmin(dsl, props);
        admin.ensureVectorSpace(null);
        assertTrue(admin.vectorSpaceExists(new VectorSpaceId("test", null)));
        verify(dsl, never()).execute(anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void createsPartialServingHnswIndexWhenMissing() {
        var dsl = mock(DSLContext.class);
        var attrResult = mock(Result.class);
        when(attrResult.into(String.class)).thenReturn(List.of("vector(1024)", "vector(1024)"));
        when(dsl.fetch(contains("pg_attribute"))).thenReturn(attrResult);
        var rq = mock(ResultQuery.class);
        when(rq.fetchOne(0, Boolean.class)).thenReturn(false);
        when(dsl.resultQuery(argThat((String sql) -> sql != null
                        && sql.contains("am.amname='hnsw'")
                        && sql.contains("a.attname='embedding'"))))
                .thenReturn(rq);

        var props = new RagVectorProperties();
        props.setDimension(1024);
        var admin = new PgVectorStoreAdmin(dsl, props);
        admin.ensureVectorSpace(null);
        verify(dsl).execute(
                "CREATE INDEX IF NOT EXISTS idx_kv_embedding_serving ON t_knowledge_vector USING hnsw (embedding vector_cosine_ops) WHERE serving_eligible = TRUE AND embedding IS NOT NULL");
    }
}
