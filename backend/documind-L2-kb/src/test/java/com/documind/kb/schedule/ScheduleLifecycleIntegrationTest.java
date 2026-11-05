package com.documind.kb.schedule;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisXMLLanguageDriver;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.documind.foundation.context.*;
import com.documind.foundation.database.MyMetaObjectHandler;
import com.documind.kb.config.KnowledgeScheduleProperties;
import com.documind.kb.dao.entity.*;
import com.documind.kb.dao.mapper.*;
import com.documind.kb.service.impl.*;
import com.documind.kb.mq.event.KnowledgeDocumentChunkEvent;
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.storage.fetcher.RemoteFileFetcher;
import com.documind.repository.vector.model.VectorChunk;
import com.documind.repository.vector.pg.PgVectorStoreService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** 只验证 KB10/11：真实 PostgreSQL/MyBatis 事务，文件系统使用可控替身。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="DOCUMIND_TEST_JDBC_URL", matches=".+")
class ScheduleLifecycleIntegrationTest {
    final String schema="kb1011_"+UUID.randomUUID().toString().replace("-", "");
    final ScheduleLockLease lease=new ScheduleLockLease("schedule","owner");
    JdbcTemplate admin,jdbc;
    DriverManagerDataSource source;
    DataSourceTransactionManager tx;
    KnowledgeFileCleanupService cleanup;
    ScheduleStateManager states;
    KnowledgeDocumentTaskService tasks;
    KnowledgeDocumentIndexWriter writer;
    KnowledgeDocumentMapper documents;
    KnowledgeBaseMapper bases;
    FileStorageService files;
    Set<String> objects=ConcurrentHashMap.newKeySet();

    @BeforeAll void setup() throws Exception {
        String url=System.getenv("DOCUMIND_TEST_JDBC_URL");
        String user=System.getenv().getOrDefault("DOCUMIND_TEST_DB_USER","postgres");
        String password=System.getenv().getOrDefault("DOCUMIND_TEST_DB_PASSWORD","postgres");
        admin=new JdbcTemplate(new DriverManagerDataSource(url,user,password));
        admin.execute("CREATE SCHEMA "+schema);
        source=new DriverManagerDataSource(url+(url.contains("?")?"&":"?")+"currentSchema="+schema+",public",user,password);
        new ResourceDatabasePopulator(new ClassPathResource("kb01-schema.sql")).execute(source);
        jdbc=new JdbcTemplate(source); tx=new DataSourceTransactionManager(source);
        var config=new MybatisConfiguration(); config.setMapUnderscoreToCamelCase(true);
        config.setDefaultScriptingLanguage(MybatisXMLLanguageDriver.class);
        var global=new GlobalConfig().setMetaObjectHandler(new MyMetaObjectHandler());
        global.setDbConfig(new GlobalConfig.DbConfig()); GlobalConfigUtils.setGlobalConfig(config,global);
        config.addMapper(KnowledgeBaseMapper.class); config.addMapper(KnowledgeDocumentMapper.class);
        config.addMapper(KnowledgeChunkMapper.class); config.addMapper(KnowledgeDocumentChunkLogMapper.class);
        config.addMapper(KnowledgeDocumentScheduleMapper.class); config.addMapper(KnowledgeDocumentScheduleExecMapper.class);
        var factory=new MybatisSqlSessionFactoryBean(); factory.setDataSource(source); factory.setConfiguration(config); factory.setGlobalConfig(global);
        var session=new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        documents=session.getMapper(KnowledgeDocumentMapper.class); bases=session.getMapper(KnowledgeBaseMapper.class);
        files=mock(FileStorageService.class); var props=new KnowledgeScheduleProperties();
        cleanup=proxy(new KnowledgeFileCleanupService(jdbc,files,tx,props));
        states=proxy(new ScheduleStateManager(session.getMapper(KnowledgeDocumentScheduleMapper.class),
            session.getMapper(KnowledgeDocumentScheduleExecMapper.class),documents,props,cleanup));
        tasks=proxy(new KnowledgeDocumentTaskService(documents,session.getMapper(KnowledgeDocumentChunkLogMapper.class),
            session.getMapper(KnowledgeDocumentScheduleMapper.class),props,bases,states));
        writer=proxy(new KnowledgeDocumentIndexWriter(documents,session.getMapper(KnowledgeChunkMapper.class),
            new PgVectorStoreService(jdbc,new ObjectMapper()),tasks,bases,
            mock(com.documind.kb.service.KnowledgeGraphSyncService.class)));
    }
    @SuppressWarnings("unchecked") <T> T proxy(T target) {
        var p=new ProxyFactory(target); p.setProxyTargetClass(true);
        p.addAdvice(new TransactionInterceptor(tx,new AnnotationTransactionAttributeSource())); return (T)p.getProxy();
    }
    @BeforeEach void resetDatabase() {
        UserContext.set(LoginUser.builder().username("system").build());
        jdbc.execute("ALTER TABLE t_knowledge_document_schedule DROP CONSTRAINT IF EXISTS reject_summary");
        jdbc.execute("ALTER TABLE t_knowledge_file_cleanup DROP CONSTRAINT IF EXISTS reject_retire");
        jdbc.execute("TRUNCATE t_knowledge_file_cleanup,t_knowledge_document_schedule_exec,t_knowledge_document_schedule,t_knowledge_document_chunk_log,t_knowledge_vector,t_knowledge_chunk,t_knowledge_document,t_knowledge_base");
        jdbc.update("INSERT INTO t_knowledge_base(id,name,embedding_model,collection_name,created_by) VALUES ('kb','KB','test-model','space','system')");
        jdbc.update("INSERT INTO t_knowledge_document(id,kb_id,doc_name,file_url,file_type,created_by,status,chunk_count,source_type,source_location,schedule_enabled,schedule_cron) VALUES ('doc','kb','old.txt','space/old','txt','system','success',1,'url','https://example.test/file',1,'0 */5 * * * *')");
        jdbc.update("INSERT INTO t_knowledge_chunk(id,kb_id,doc_id,chunk_index,content,created_by) VALUES ('old-chunk','kb','doc',0,'old','system')");
        jdbc.update("INSERT INTO t_knowledge_vector(id,collection_name,content,metadata,embedding) VALUES ('old-chunk','space','old','{\"doc_id\":\"doc\"}','[1,0,0]')");
        jdbc.update("INSERT INTO t_knowledge_document_schedule(id,doc_id,kb_id,cron_expr,enabled,lock_owner,lock_until,next_run_time,last_content_hash) VALUES ('schedule','doc','kb','0 */5 * * * *',1,'owner',CURRENT_TIMESTAMP+interval '15 minutes',CURRENT_TIMESTAMP-interval '1 minute','oldhash')");
        objects.clear(); objects.add("space/old"); reset(files);
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(),"存储 DELETE 不能占数据库事务");
            objects.remove(call.getArgument(0)); return null;
        }).when(files).deleteByUrl(anyString());
    }
    @AfterEach void clearContext() { UserContext.clear(); }
    @AfterAll void teardown() { if(admin!=null) admin.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE"); }
    ScheduleStateManager.Started begin() { return Objects.requireNonNull(states.begin(lease)); }
    String stage(ScheduleStateManager.Started started) {
        var fetched=RemoteFileFetcher.RemoteFetchResult.changed(null,8,"text/plain","new.txt","newhash","newetag","modified");
        String key=states.stage(lease,started.execution().getId(),"space",fetched); objects.add(key); return key;
    }
    KnowledgeDocumentChunkEvent accept(ScheduleStateManager.Started started) {
        var event=tasks.prepare(started.document(),"system"); event.setTaskId(started.execution().getId()); tasks.accept(event,lease); return event;
    }
    void publish(KnowledgeDocumentChunkEvent event,String key) {
        var claim=tasks.claim(event); assertNotNull(claim);
        var prepared=claim.document(); prepared.setFileUrl(key); prepared.setDocName("new.txt"); prepared.setFileSize(8L);
        var chunk=KnowledgeChunkDO.builder().id("new-chunk").kbId("kb").docId("doc").chunkIndex(0).content("new").enabled(1).createdBy("system").build();
        var vector=VectorChunk.builder().chunkId("new-chunk").content("new").metadata(Map.of("doc_id","doc","kb_id","kb"))
            .embedding(new float[]{0f,1f,0f}).build();
        writer.replace(prepared,bases.selectById("kb"),List.of(chunk),List.of(vector),claim.task());
    }
    String text(String sql) { return jdbc.queryForObject(sql,String.class); }
    int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM "+table,Integer.class); }
    void due() { jdbc.update("UPDATE t_knowledge_file_cleanup SET next_attempt_time=CURRENT_TIMESTAMP-interval '1 second'"); }
    void assertOldVersion() {
        assertEquals("space/old",documents.selectById("doc").getFileUrl());
        assertEquals("old",text("SELECT content FROM t_knowledge_vector"));
        assertEquals("old",text("SELECT content FROM t_knowledge_chunk WHERE deleted=0"));
        assertEquals("oldhash",text("SELECT last_content_hash FROM t_knowledge_document_schedule"));
        assertTrue(objects.contains("space/old"));
    }
    @Test void successPublishesSummaryMetadataIndexAndRetirementTogether() {
        var s=begin(); String key=stage(s); publish(accept(s),key);
        assertEquals(key,documents.selectById("doc").getFileUrl()); assertEquals("new",text("SELECT content FROM t_knowledge_vector"));
        assertEquals("success",text("SELECT last_status FROM t_knowledge_document_schedule"));
        assertEquals("newhash",text("SELECT last_content_hash FROM t_knowledge_document_schedule"));
        assertEquals("success",text("SELECT status FROM t_knowledge_document_schedule_exec"));
        assertEquals("pending",text("SELECT state FROM t_knowledge_file_cleanup"));
        assertTrue(objects.contains("space/old")); assertEquals(1,cleanup.cleanDue());
        assertFalse(objects.contains("space/old")); assertTrue(objects.contains(key));
        assertEquals(0,cleanup.cleanDue());
    }
    @Test void failedSummaryRollsBackAllPublishedData() {
        var s=begin(); String key=stage(s); var event=accept(s);
        jdbc.execute("ALTER TABLE t_knowledge_document_schedule ADD CONSTRAINT reject_summary CHECK (last_content_hash <> 'newhash')");
        assertThrows(RuntimeException.class,() -> publish(event,key)); assertOldVersion();
        assertEquals("staged",text("SELECT state FROM t_knowledge_file_cleanup"));
        tasks.fail(event,"summary SQL failed"); assertEquals(1,cleanup.cleanDue());
        assertFalse(objects.contains(key)); assertEquals("failed",text("SELECT status FROM t_knowledge_document_schedule_exec"));
    }
    @Test void failedRetirementRecordAlsoRollsBackPublication() {
        var s=begin(); String key=stage(s); var event=accept(s);
        jdbc.execute("ALTER TABLE t_knowledge_file_cleanup ADD CONSTRAINT reject_retire CHECK (file_url <> 'space/old')");
        assertThrows(RuntimeException.class,() -> publish(event,key)); assertOldVersion();
        assertEquals("staged",text("SELECT state FROM t_knowledge_file_cleanup"));
    }
    @Test void crashDuringDownloadIsRecoveredWithoutAChunkTask() {
        begin(); assertEquals(0,count("t_knowledge_document_chunk_log"));
        jdbc.update("UPDATE t_knowledge_document_schedule_exec SET deadline=CURRENT_TIMESTAMP-interval '1 second'");
        assertEquals(1,states.recoverExpired()); assertEquals(0,states.recoverExpired());
        assertEquals("failed",text("SELECT status FROM t_knowledge_document_schedule_exec"));
        assertNotNull(text("SELECT end_time::text FROM t_knowledge_document_schedule_exec"));
        assertEquals("failed",text("SELECT last_status FROM t_knowledge_document_schedule"));
        assertNotNull(text("SELECT next_run_time::text FROM t_knowledge_document_schedule")); assertOldVersion();
    }
    @Test void chunkDeadlineIncludesTimeAlreadySpentDownloading() {
        var s=begin(); stage(s);
        jdbc.update("UPDATE t_knowledge_document_schedule_exec SET deadline=CURRENT_TIMESTAMP+interval '1 minute'");
        accept(s);
        assertEquals(text("SELECT date_trunc('milliseconds',deadline)::text FROM t_knowledge_document_schedule_exec"),text("SELECT deadline::text FROM t_knowledge_document_chunk_log"));
    }
    @Test void unchangedSourceAdvancesScheduleWithoutReplacingIndex() {
        var s=begin(); assertTrue(states.markSkippedIfOwned(lease,s.context(),RemoteFileFetcher.RemoteFetchResult.skipped("same hash","newetag",null,"oldhash")));
        assertEquals("skipped",text("SELECT status FROM t_knowledge_document_schedule_exec"));
        assertEquals("newetag",text("SELECT last_etag FROM t_knowledge_document_schedule"));
        assertEquals(0,count("t_knowledge_file_cleanup")); assertEquals(0,count("t_knowledge_document_chunk_log")); assertOldVersion();
    }
    @Test void leaseLossBeforeUploadRejectsStagingAndEndsOldExecution() {
        var s=begin(); jdbc.update("UPDATE t_knowledge_document_schedule SET lock_owner='other'");
        assertThrows(RuntimeException.class,() -> stage(s));
        assertFalse(states.markFailedIfOwned(lease,s.context(),"lease lost"));
        assertEquals("failed",text("SELECT status FROM t_knowledge_document_schedule_exec"));
        assertEquals("other",text("SELECT lock_owner FROM t_knowledge_document_schedule")); assertOldVersion();
    }
    @Test void leaseLossAfterUploadRejectsPublicationAndOnlyReclaimsCandidate() {
        var s=begin(); String key=stage(s); var event=accept(s);
        jdbc.update("UPDATE t_knowledge_document_schedule SET lock_owner='other'");
        assertThrows(RuntimeException.class,() -> tasks.claim(event)); tasks.fail(event,"lease lost");
        assertEquals(1,cleanup.cleanDue()); assertFalse(objects.contains(key)); assertOldVersion();
    }
    @Test void failedDeleteRetriesOnlyStorageAndRetainsErrorAndAttemptCount() {
        var s=begin(); String key=stage(s); states.markFailedIfOwned(lease,s.context(),"upload failed");
        doThrow(new IllegalStateException("storage unavailable")).doAnswer(call -> { objects.remove(key); return null; }).when(files).deleteByUrl(key);
        assertEquals(0,cleanup.cleanDue()); assertEquals("pending",text("SELECT state FROM t_knowledge_file_cleanup"));
        assertTrue(text("SELECT last_error FROM t_knowledge_file_cleanup").contains("storage unavailable"));
        due(); assertEquals(1,cleanup.cleanDue()); assertFalse(objects.contains(key));
        assertEquals(2,jdbc.queryForObject("SELECT attempts FROM t_knowledge_file_cleanup",Integer.class));
        assertEquals(0,count("t_knowledge_document_chunk_log")); assertOldVersion();
    }
    @Test void tombstoneReclaimsLateUploadAfterTimeout() {
        var s=begin(); String key=stage(s); states.markFailedIfOwned(lease,s.context(),"timeout");
        assertEquals(1,cleanup.cleanDue()); assertFalse(objects.contains(key));
        objects.add(key); due(); assertEquals(1,cleanup.cleanDue()); assertFalse(objects.contains(key)); assertOldVersion();
    }
    @Test void activeCandidateIsNotEligibleForCleanup() {
        var s=begin(); String key=stage(s); assertEquals(0,cleanup.cleanDue()); assertTrue(objects.contains(key)); verifyNoInteractions(files);
    }
    @Test void referencedFileIsNeverDeleted() {
        jdbc.update("INSERT INTO t_knowledge_file_cleanup(id,doc_id,file_url,state,next_attempt_time) VALUES ('q','doc','space/old','pending',CURRENT_TIMESTAMP)");
        assertEquals(0,cleanup.cleanDue()); verifyNoInteractions(files); assertOldVersion();
    }
    @Test void expiredDeletionClaimRecoversAfterCleanerCrash() {
        jdbc.update("INSERT INTO t_knowledge_file_cleanup(id,doc_id,file_url,state,attempts,next_attempt_time) VALUES ('q','doc','space/already-deleted','deleting',1,CURRENT_TIMESTAMP-interval '1 second')");
        assertEquals(1,cleanup.cleanDue()); assertEquals("deleted",text("SELECT state FROM t_knowledge_file_cleanup"));
        assertEquals(2,jdbc.queryForObject("SELECT attempts FROM t_knowledge_file_cleanup",Integer.class));
    }
    @Test void concurrentCleanersClaimEachObjectOnce() throws Exception {
        var s=begin(); String key=stage(s); states.markFailedIfOwned(lease,s.context(),"failed");
        var entered=new CountDownLatch(1); var release=new CountDownLatch(1);
        doAnswer(call -> { entered.countDown(); assertTrue(release.await(5,TimeUnit.SECONDS)); objects.remove(key); return null; }).when(files).deleteByUrl(key);
        var executor=Executors.newSingleThreadExecutor();
        try { var first=executor.submit(() -> cleanup.cleanDue()); assertTrue(entered.await(5,TimeUnit.SECONDS));
            assertEquals(0,cleanup.cleanDue()); release.countDown(); assertEquals(1,first.get(5,TimeUnit.SECONDS));
            verify(files,times(1)).deleteByUrl(key);
        } finally { release.countDown(); executor.shutdownNow(); }
    }
    @Test void retirementIsInvisibleUntilPublicationCommits() {
        var s=begin(); String key=stage(s); var event=accept(s);
        new TransactionTemplate(tx).execute(status -> {
            publish(event,key); assertEquals(0,cleanup.cleanDue()); assertTrue(objects.contains("space/old")); return null;
        });
        assertEquals(1,cleanup.cleanDue()); assertFalse(objects.contains("space/old")); assertTrue(objects.contains(key));
    }
    @Test void rejectedPublicationCannotBeReplayedByCleanup() {
        var s=begin(); String key=stage(s); var event=accept(s);
        jdbc.update("UPDATE t_knowledge_document_schedule_exec SET deadline=CURRENT_TIMESTAMP-interval '1 second'");
        assertThrows(RuntimeException.class,() -> tasks.claim(event));
        jdbc.update("UPDATE t_knowledge_document_chunk_log SET deadline=CURRENT_TIMESTAMP-interval '1 second'");
        tasks.recoverExpired(); states.recoverExpired(); cleanup.cleanDue();
        assertOldVersion(); assertFalse(objects.contains(key)); assertEquals("failed",text("SELECT status FROM t_knowledge_document_chunk_log"));
    }
    @Test void expiryDuringIndexWriteRollsBackTheEntirePublication() {
        var s=begin(); String key=stage(s); var event=accept(s);
        var claim=tasks.claim(event); assertNotNull(claim);
        jdbc.update("UPDATE t_knowledge_document_schedule_exec SET deadline=CURRENT_TIMESTAMP+interval '1 second'");
        jdbc.execute("CREATE OR REPLACE FUNCTION "+schema+".delay_chunk() RETURNS trigger AS $$ BEGIN PERFORM pg_sleep(1.2); RETURN NEW; END; $$ LANGUAGE plpgsql");
        jdbc.execute("CREATE TRIGGER delay_chunk BEFORE INSERT ON t_knowledge_chunk FOR EACH ROW EXECUTE FUNCTION "+schema+".delay_chunk()");
        try {
            var prepared=claim.document(); prepared.setFileUrl(key);
            var chunk=KnowledgeChunkDO.builder().id("new-chunk").kbId("kb").docId("doc").chunkIndex(0).content("new").enabled(1).createdBy("system").build();
            var vector=new VectorChunk("new-chunk",0,"new",Map.of("doc_id","doc"),new float[]{0,1,0});
            assertThrows(RuntimeException.class,() -> writer.replace(prepared,bases.selectById("kb"),List.of(chunk),List.of(vector),claim.task()));
            assertOldVersion(); tasks.fail(event,"timed out during SQL"); assertEquals(1,cleanup.cleanDue());
        } finally { jdbc.execute("DROP TRIGGER delay_chunk ON t_knowledge_chunk"); }
    }
    @Test void migrationCanRunTwiceAndOnlyTerminatesLegacyExecutions() {
        var active=begin();
        jdbc.update("INSERT INTO t_knowledge_document_schedule_exec(id,schedule_id,doc_id,kb_id,status) VALUES ('legacy','schedule','doc','kb','running')");
        var migration=new ResourceDatabasePopulator(new FileSystemResource("../../docs/database/migrations/20261028_kb_refresh_cleanup.sql"));
        migration.execute(source); migration.execute(source);
        assertEquals("failed",text("SELECT status FROM t_knowledge_document_schedule_exec WHERE id='legacy'"));
        assertEquals("running",jdbc.queryForObject("SELECT status FROM t_knowledge_document_schedule_exec WHERE id=?",String.class,active.execution().getId()));
        assertNotNull(text("SELECT end_time::text FROM t_knowledge_document_schedule_exec WHERE id='legacy'"));
    }

}
