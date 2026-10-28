package com.documind.repository.vector.pg;

import com.documind.repository.vector.config.RagVectorProperties;
import com.documind.repository.vector.model.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DOCUMIND_TEST_JDBC_URL",matches=".+")
class VectorSpaceContractTest {
    String schema="kb20_"+UUID.randomUUID().toString().replace("-","");
    JdbcTemplate admin,jdbc;
    PgVectorStoreAdmin spaces;
    @BeforeEach void setup() {
        String url=System.getenv("DOCUMIND_TEST_JDBC_URL"),user=System.getenv().getOrDefault("DOCUMIND_TEST_DB_USER","postgres"),password=System.getenv().getOrDefault("DOCUMIND_TEST_DB_PASSWORD","postgres");
        admin=new JdbcTemplate(new DriverManagerDataSource(url,user,password)); admin.execute("CREATE SCHEMA "+schema);
        jdbc=new JdbcTemplate(new DriverManagerDataSource(url+(url.contains("?")?"&":"?")+"currentSchema="+schema+",public",user,password));
        jdbc.execute("CREATE TABLE t_knowledge_vector(id text,collection_name text,embedding vector(3))");
        var props=new RagVectorProperties(); props.setDimension(3); spaces=new PgVectorStoreAdmin(jdbc,props);
    }
    @AfterEach void cleanup() { if(admin!=null) admin.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE"); }
    VectorSpaceSpec spec(int dimension) { return VectorSpaceSpec.builder().spaceId(VectorSpaceId.builder().logicalName("space").build()).dimension(dimension).build(); }
    @Test void emptySharedTableIsReadyOnlyAfterDimensionAndIndexAreValid() {
        var id=VectorSpaceId.builder().logicalName("space").build();
        assertFalse(spaces.vectorSpaceExists(id)); spaces.ensureVectorSpace(spec(3)); spaces.ensureVectorSpace(spec(3));
        assertTrue(spaces.vectorSpaceExists(id)); assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_vector",Integer.class));
    }
    @Test void actualColumnDimensionMismatchIsRejectedEvenIfIndexAlreadyExists() {
        spaces.ensureVectorSpace(spec(3)); jdbc.execute("ALTER TABLE t_knowledge_vector ALTER COLUMN embedding TYPE vector(2)");
        assertThrows(RuntimeException.class,() -> spaces.ensureVectorSpace(spec(3)));
        assertFalse(spaces.vectorSpaceExists(VectorSpaceId.builder().logicalName("space").build()));
    }
    @Test void modelDeclarationMustMatchConfiguredAndPhysicalDimension() {
        assertThrows(RuntimeException.class,() -> spaces.ensureVectorSpace(spec(2)));
    }
    @Test void sameIndexNameInAnotherSchemaCannotSkipInitialization() {
        String other=schema+"_other"; admin.execute("CREATE SCHEMA "+other);
        try { admin.execute("CREATE TABLE "+other+".other_table(id int)"); admin.execute("CREATE INDEX idx_kv_embedding_hnsw ON "+other+".other_table(id)");
            spaces.ensureVectorSpace(spec(3));
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE schemaname=? AND indexname='idx_kv_embedding_hnsw'",Integer.class,schema));
        } finally { admin.execute("DROP SCHEMA "+other+" CASCADE"); }
    }
}
