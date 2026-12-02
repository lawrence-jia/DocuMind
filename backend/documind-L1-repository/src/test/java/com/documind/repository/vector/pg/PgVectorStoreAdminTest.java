package com.documind.repository.vector.pg;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.documind.repository.vector.config.RagVectorProperties;
import com.documind.repository.vector.model.VectorSpaceId;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

class PgVectorStoreAdminTest {

    @Test
    void recognizesBaselineHnswIndexRegardlessOfName() {
        var jdbc = mock(JdbcTemplate.class);
        var props = new RagVectorProperties();
        props.setDimension(768);
        when(jdbc.queryForList(contains("pg_attribute"), eq(String.class))).thenReturn(List.of("vector(768)"));
        when(jdbc.queryForObject(argThat(sql -> sql.contains("am.amname='hnsw'")
                        && sql.contains("a.attname='embedding'") && !sql.contains("idx_kv_embedding_hnsw")),
                eq(Boolean.class))).thenReturn(true);

        var admin = new PgVectorStoreAdmin(jdbc, props);
        admin.ensureVectorSpace(null);
        assertTrue(admin.vectorSpaceExists(new VectorSpaceId("test", null)));
        verify(jdbc, never()).execute(anyString());
    }
}
