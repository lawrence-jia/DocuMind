package com.documind.app;

import com.documind.app.migration.DatabaseMigrations;
import com.documind.app.audit.service.AuditRetentionJob;
import com.documind.app.profile.AvatarCleanupJob;
import com.documind.repository.storage.config.RagStorageProperties;
import com.documind.repository.storage.spi.s3.S3ObjectStorageClientImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import com.documind.app.profile.AvatarAssetMapper;
import com.documind.repository.audit.dao.mapper.BizChangeLogMapper;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import software.amazon.awssdk.auth.credentials.*;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import java.net.URI;
import java.sql.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** Only the published disposable stack, never the business database at port 5432. */
@EnabledIfEnvironmentVariable(named="DOCUMIND_PRODUCT_JDBC",matches="jdbc:postgresql://localhost:15432/documind_smoke")
class ProductInfrastructureIT {
    private String url(){return System.getenv("DOCUMIND_PRODUCT_JDBC");}
    private String password(){return System.getenv("DOCUMIND_PRODUCT_PASSWORD");}
    private Connection connect(String target) throws Exception {return DriverManager.getConnection(target,"postgres",password());}
    private interface DatabaseCheck {void run(String databaseUrl) throws Exception;}
    private void legacy(DatabaseCheck check) throws Exception {
        String name="documind_contract_"+UUID.randomUUID().toString().replace("-","");
        String admin=url().replace("/documind_smoke","/postgres"),target=url().replace("/documind_smoke","/"+name);
        try(var connection=connect(admin);var command=connection.createStatement()){command.execute("CREATE DATABASE "+name);}
        try {
            try(var stream=getClass().getResourceAsStream("/db/migration/V1__baseline.sql");var connection=connect(target);var command=connection.createStatement()) {
                command.execute(new String(stream.readAllBytes(),StandardCharsets.UTF_8));
            }
            check.run(target);
        } finally {try(var connection=connect(admin);var command=connection.createStatement()){command.execute("DROP DATABASE "+name);}}
    }
    @Test void legacyAdoptionMigratesChunkSettingsAndPreservesPublishedContent() throws Exception {
        legacy(target->{
            try(var c=connect(target);var q=c.createStatement()) {
                q.execute("ALTER TABLE t_user ALTER COLUMN avatar TYPE VARCHAR(128)");
                q.execute("INSERT INTO t_user(id,username,password,role,deleted) VALUES ('1','legacy-member','old-password','user',0)");
                q.execute("INSERT INTO t_knowledge_base(id,name,embedding_model,collection_name,created_by) VALUES ('legacy-kb','legacy','model','legacy','1')");
                q.execute("INSERT INTO t_knowledge_document(id,kb_id,doc_name,file_url,file_type,created_by,chunk_strategy,chunk_config) VALUES ('legacy-doc','legacy-kb','Legacy Title','source','txt','1','fixed_size','{\"chunkSize\":4,\"overlapSize\":1}'),('legacy-nochunk','legacy-kb','No chunk','source','txt','1','fixed_size','{\"chunkSize\":-1}'),('legacy-badconfig','legacy-kb','Bad config','source','txt','1','fixed_size','{\"chunkSize\":\"broken\"}')");
                q.execute("INSERT INTO t_knowledge_chunk(id,kb_id,doc_id,chunk_index,content,created_by) VALUES ('legacy-chunk','legacy-kb','legacy-doc',0,'原文😀未丢失','1')");
            }
            var flyway=DatabaseMigrations.configure(target,"postgres",password());
            assertThrows(DatabaseMigrations.AdoptionException.class,()->DatabaseMigrations.migrate(flyway,false));
            var previous = org.flywaydb.core.Flyway.configure()
                    .configuration(flyway.getConfiguration()).target("20").load();
            DatabaseMigrations.migrate(previous, true);
            try (var c = connect(target); var q = c.createStatement()) {
                q.execute("""
                        INSERT INTO t_knowledge_document
                            (id,kb_id,doc_name,file_url,file_type,created_by,chunk_strategy,chunk_config)
                        VALUES
                            ('late-window','legacy-kb','Fixed window','source','txt','1','fixed_size',
                              '{"chunkSize":640,"overlapSize":60}'),
                            ('late-boundary','legacy-kb','Text boundary','source','txt','1','structure_aware',
                              '{"targetChars":1200,"overlapChars":120,"minChars":600,"maxChars":1600}')
                        """);
            }
            var v21 = org.flywaydb.core.Flyway.configure()
                    .configuration(flyway.getConfiguration()).target("21").load();
            DatabaseMigrations.migrate(v21, false);
            try (var c = connect(target); var q = c.createStatement()) {
                q.execute("""
                        INSERT INTO t_knowledge_document
                            (id,kb_id,doc_name,file_url,file_type,created_by,process_mode,chunk_strategy,chunk_config)
                        VALUES ('alias-doc','legacy-kb','Recursive','source','txt','1','chunk',' Legacy ',
                                '{"chunkSize":768,"overlapSize":42}')
                        """);
                q.execute("""
                        INSERT INTO t_knowledge_document_chunk_log
                            (id,doc_id,status,process_mode,chunk_strategy,reprocess_stage)
                        VALUES ('alias-task','alias-doc','pending','chunk','legacy','index')
                        """);
            }
            DatabaseMigrations.migrate(flyway, false);
            assertEquals(0, flyway.info().pending().length);
            try (var c = connect(target); var q = c.createStatement();
                 var rows = q.executeQuery("SELECT fallback_policy FROM t_knowledge_base WHERE id='legacy-kb'")) {
                assertTrue(rows.next());
                assertEquals("STRICT_ABSTAIN", rows.getString(1));
            }
            try (var c = connect(target); var q = c.createStatement(); var rows = q.executeQuery("""
                    SELECT d.chunk_strategy, d.chunk_config->>'chunkSize', d.chunk_config->>'overlapSize',
                           t.chunk_strategy, t.status, t.reprocess_stage
                    FROM t_knowledge_document d JOIN t_knowledge_document_chunk_log t ON t.doc_id=d.id
                    WHERE t.id='alias-task'
                    """)) {
                assertTrue(rows.next());
                assertEquals("recursive", rows.getString(1));
                assertEquals("768", rows.getString(2));
                assertEquals("42", rows.getString(3));
                assertEquals("recursive", rows.getString(4));
                assertEquals("pending", rows.getString(5));
                assertEquals("index", rows.getString(6));
            }
            try (var c = connect(target); var q = c.createStatement(); var rows = q.executeQuery("""
                    SELECT column_name FROM information_schema.columns
                    WHERE table_schema='public' AND column_name='process_mode'
                      AND table_name IN ('t_knowledge_document','t_knowledge_document_chunk_log')
                    """)) {
                assertFalse(rows.next());
            }
            try(var c=connect(target);var q=c.createStatement();var rows=q.executeQuery("SELECT chunk_strategy,chunk_config->>'chunkSize' FROM t_knowledge_document WHERE id='legacy-doc'")){assertTrue(rows.next());assertEquals("auto",rows.getString(1));assertEquals("4",rows.getString(2));}
            try(var c=connect(target);var q=c.createStatement();var rows=q.executeQuery("SELECT content,index_content FROM t_knowledge_chunk WHERE id='legacy-chunk'")){assertTrue(rows.next());assertEquals("原文😀未丢失",rows.getString(1));assertEquals("Legacy Title\n原文😀未丢失",rows.getString(2));}
            try (var c = connect(target); var q = c.createStatement(); var rows = q.executeQuery("""
                    SELECT id, chunk_strategy, chunk_config->>'chunkSize', chunk_config->>'overlapSize',
                           chunk_config->>'enableParentChild', chunk_config->>'minChars'
                    FROM t_knowledge_document
                    WHERE id IN ('late-boundary', 'late-window', 'legacy-nochunk')
                    ORDER BY id
                    """)) {
                for (var expected : java.util.List.of(
                        java.util.List.of("late-boundary", "1200", "120"),
                        java.util.List.of("late-window", "640", "60"),
                        java.util.List.of("legacy-nochunk", "512", "80"))) {
                    assertTrue(rows.next());
                    assertEquals(expected.get(0), rows.getString(1));
                    assertEquals("auto", rows.getString(2));
                    assertEquals(expected.get(1), rows.getString(3));
                    assertEquals(expected.get(2), rows.getString(4));
                    assertEquals("false", rows.getString(5));
                    assertNull(rows.getString(6));
                }
                assertFalse(rows.next());
            }
            try(var c=connect(target);var q=c.createStatement();var rows=q.executeQuery("SELECT chunk_config->>'chunkSize' FROM t_knowledge_document WHERE id='legacy-badconfig'")){assertTrue(rows.next());assertEquals("512",rows.getString(1));}
            try(var c=connect(target);var q=c.createStatement();var rows=q.executeQuery("SELECT password,preferences->>'theme' FROM t_user WHERE id='1'")) {
                assertTrue(rows.next());assertEquals("old-password",rows.getString(1));assertEquals("system",rows.getString(2));
            }
        });
    }
    @Test void incompatibleLegacySchemaIsNotMarkedAsAdopted() throws Exception {
        legacy(target->{
            try(var c=connect(target);var q=c.createStatement()){q.execute("ALTER TABLE t_user DROP COLUMN role");}
            var flyway=DatabaseMigrations.configure(target,"postgres",password());
            assertThrows(DatabaseMigrations.AdoptionException.class,()->DatabaseMigrations.migrate(flyway,true));
            try(var c=connect(target);var q=c.createStatement();var rows=q.executeQuery("SELECT count(*) FROM information_schema.tables WHERE table_schema='public' AND table_name='flyway_schema_history'")) {rows.next();assertEquals(0,rows.getInt(1));}
        });
    }
    @Test void olderImageCannotIgnoreAFutureMigration() throws Exception {
        legacy(target->{
            var flyway=DatabaseMigrations.configure(target,"postgres",password());DatabaseMigrations.migrate(flyway,true);
            try(var c=connect(target);var q=c.createStatement()) {q.execute("INSERT INTO flyway_schema_history(installed_rank,version,description,type,script,checksum,installed_by,execution_time,success) VALUES (999,'99','future','SQL','V99__future.sql',123,'test',0,true)");}
            assertThrows(RuntimeException.class,()->DatabaseMigrations.migrate(flyway,false));
        });
    }
    private DriverManagerDataSource source() {return new DriverManagerDataSource(url(),"postgres",password());}
    private <T> T mapper(DriverManagerDataSource source, Class<T> type) throws Exception {
        var dsl = DSL.using(source, SQLDialect.POSTGRES, new org.jooq.conf.Settings().withRenderSchema(false));
        return type.getConstructor(org.jooq.DSLContext.class).newInstance(dsl);
    }

    @Test void retentionDeletesOnlyExpiredAuditRows() throws Exception {
        var source=source();var jdbc=new JdbcTemplate(source);
        jdbc.update("INSERT INTO t_biz_change_log(id,biz_type,biz_id,operation_type,create_time) VALUES ('contract-old','SMOKE','contract','CREATE',CURRENT_TIMESTAMP-INTERVAL '181 days'),('contract-recent','SMOKE','contract','CREATE',CURRENT_TIMESTAMP)");
        try {
            var job=new AuditRetentionJob(mapper(source, BizChangeLogMapper.class),new DataSourceTransactionManager(source),true,180,"0 17 2 * * *");job.clean();
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM t_biz_change_log WHERE id='contract-old'",Integer.class));
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM t_biz_change_log WHERE id='contract-recent'",Integer.class));
            assertEquals("SUCCESS",job.policy().lastRun().status());
        } finally {jdbc.update("DELETE FROM t_biz_change_log WHERE id IN ('contract-old','contract-recent')");}
    }
    @Test void registeredAvatarCleanupKeepsTheReferencedImage() throws Exception {
        var source=source();var jdbc=new JdbcTemplate(source);var credentials=StaticCredentialsProvider.create(AwsBasicCredentials.create(System.getenv("DOCUMIND_PRODUCT_S3_KEY"),System.getenv("DOCUMIND_PRODUCT_S3_SECRET")));
        var props=new RagStorageProperties();props.getS3().setPublicUrl("http://localhost:19000");
        String live="avatars/42/"+UUID.randomUUID()+".png",old="avatars/42/"+UUID.randomUUID()+".png";
        try(var s3=S3Client.builder().endpointOverride(URI.create("http://localhost:19000")).region(Region.US_EAST_1).forcePathStyle(true).credentialsProvider(credentials).build();
            var signer=S3Presigner.builder().endpointOverride(URI.create("http://localhost:19000")).region(Region.US_EAST_1).credentialsProvider(credentials).build()) {
            var storage=new S3ObjectStorageClientImpl(s3,signer,props);
            storage.putAsset(props.getAssetBucket(),live,new byte[]{1},"image/png",Duration.ofSeconds(2));storage.putAsset(props.getAssetBucket(),old,new byte[]{1},"image/png",Duration.ofSeconds(2));
            jdbc.update("INSERT INTO t_user(id,username,password,role,avatar_key,avatar,deleted) VALUES ('42','contract-avatar-user','unused','user',?,?,0)",live,storage.buildPublicUrl(props.getAssetBucket(),live));
            for(String key:new String[]{live,old}) jdbc.update("INSERT INTO t_user_avatar_asset(object_key,user_id,public_url,create_time) VALUES (?,'42',?,CURRENT_TIMESTAMP-INTERVAL '2 days')",key,storage.buildPublicUrl(props.getAssetBucket(),key));
            try {
                new AvatarCleanupJob(mapper(source, AvatarAssetMapper.class),new DataSourceTransactionManager(source),storage,props).clean();
                assertTrue(storage.objectExists(props.getAssetBucket(),live));assertFalse(storage.objectExists(props.getAssetBucket(),old));
                assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM t_user_avatar_asset WHERE object_key=?",Integer.class,live));
                assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM t_user_avatar_asset WHERE object_key=?",Integer.class,old));
            } finally {
                jdbc.update("DELETE FROM t_user WHERE id='42'");jdbc.update("DELETE FROM t_user_avatar_asset WHERE object_key IN (?,?)",live,old);
                storage.deleteAsset(props.getAssetBucket(),live,Duration.ofSeconds(2));storage.deleteAsset(props.getAssetBucket(),old,Duration.ofSeconds(2));
            }
        }
    }
}
