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
    private void migrationSchema() {
        jdbc.execute("CREATE TABLE t_knowledge_document(id text)");
        jdbc.execute("CREATE TABLE t_knowledge_document_chunk_log(status text)");
        jdbc.execute("ALTER TABLE t_knowledge_vector ALTER COLUMN embedding TYPE vector(1536)");
        jdbc.execute("CREATE INDEX idx_migration_hnsw ON t_knowledge_vector USING hnsw (embedding vector_cosine_ops)");
    }
    private void migrate() throws Exception {
        java.nio.file.Path root = java.nio.file.Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !java.nio.file.Files.exists(root.resolve("docs/database/migrations/20261104_embedding_768.sql"))) root = root.getParent();
        assertNotNull(root);
        jdbc.execute(java.nio.file.Files.readString(root.resolve("docs/database/migrations/20261104_embedding_768.sql")));
    }
    private String columnType() {
        return jdbc.queryForObject("SELECT format_type(atttypid, atttypmod) FROM pg_attribute WHERE attrelid='t_knowledge_vector'::regclass AND attname='embedding'", String.class);
    }
    @Test void emptyLegacyTableMigratesAndIsIdempotent() throws Exception {
        migrationSchema(); migrate(); migrate();
        assertEquals("vector(768)", columnType());
        assertTrue(Boolean.TRUE.equals(jdbc.queryForObject("SELECT indisvalid FROM pg_index WHERE indexrelid='idx_migration_hnsw'::regclass", Boolean.class)));
    }
    @Test void populated768TableRemainsUnchanged() throws Exception {
        migrationSchema();
        jdbc.execute("ALTER TABLE t_knowledge_vector ALTER COLUMN embedding TYPE vector(768)");
        jdbc.execute("INSERT INTO t_knowledge_vector(id,embedding) VALUES ('current', array_fill(0.1::real, ARRAY[768])::vector)");
        migrate();
        assertEquals("vector(768)", columnType());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM t_knowledge_vector", Integer.class));
    }
    @Test void nonemptyLegacyTableIsNotChanged() {
        migrationSchema();
        jdbc.update("INSERT INTO t_knowledge_vector(id,embedding) VALUES (?, array_fill(0.1::real, ARRAY[1536])::vector)", "old");
        assertThrows(org.springframework.dao.DataAccessException.class, this::migrate);
        assertEquals("vector(1536)", columnType());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM t_knowledge_vector", Integer.class));
    }
    @Test void pendingTaskPreventsMigration() {
        migrationSchema(); jdbc.execute("INSERT INTO t_knowledge_document_chunk_log VALUES ('pending')");
        assertThrows(org.springframework.dao.DataAccessException.class, this::migrate);
        assertEquals("vector(1536)", columnType());
    }
    private void migrateModelId() throws Exception {
        java.nio.file.Path root = java.nio.file.Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (root != null && !java.nio.file.Files.exists(root.resolve("docs/database/migrations/20261104_embedding_model_id.sql"))) root = root.getParent();
        assertNotNull(root);
        jdbc.execute(java.nio.file.Files.readString(root.resolve("docs/database/migrations/20261104_embedding_model_id.sql")));
    }
    @Test void modelIdMigrationIsIdempotentAndKeepsVectors() throws Exception {
        migrationSchema();
        jdbc.execute("CREATE TABLE t_knowledge_base(embedding_model text)");
        jdbc.execute("INSERT INTO t_knowledge_base VALUES ('snowflake-arctic-embed-1536'), ('other')");
        migrate();
        jdbc.execute("INSERT INTO t_knowledge_vector(id,embedding) VALUES ('current', array_fill(0.1::real, ARRAY[768])::vector)");
        migrateModelId(); migrateModelId();
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM t_knowledge_base WHERE embedding_model='snowflake-arctic-embed-768'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM t_knowledge_base WHERE embedding_model='other'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM t_knowledge_vector", Integer.class));
    }
    @Test void modelIdMigrationRejectsWrongDimensionAndActiveTask() throws Exception {
        migrationSchema();
        jdbc.execute("CREATE TABLE t_knowledge_base(embedding_model text)");
        jdbc.execute("INSERT INTO t_knowledge_base VALUES ('snowflake-arctic-embed-1536')");
        assertThrows(org.springframework.dao.DataAccessException.class, this::migrateModelId);
        migrate();
        jdbc.execute("INSERT INTO t_knowledge_document_chunk_log VALUES ('running')");
        assertThrows(org.springframework.dao.DataAccessException.class, this::migrateModelId);
        assertEquals("snowflake-arctic-embed-1536", jdbc.queryForObject("SELECT embedding_model FROM t_knowledge_base", String.class));
    }
    @Test void sameIndexNameInAnotherSchemaCannotSkipInitialization() {
        String other=schema+"_other"; admin.execute("CREATE SCHEMA "+other);
        try { admin.execute("CREATE TABLE "+other+".other_table(id int)"); admin.execute("CREATE INDEX idx_kv_embedding_hnsw ON "+other+".other_table(id)");
            spaces.ensureVectorSpace(spec(3));
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE schemaname=? AND indexname='idx_kv_embedding_hnsw'",Integer.class,schema));
        } finally { admin.execute("DROP SCHEMA "+other+" CASCADE"); }
    }
}
