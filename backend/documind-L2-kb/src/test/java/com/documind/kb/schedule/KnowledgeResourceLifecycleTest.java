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

/** 只验证 KB12/13/14：真实 PostgreSQL/MyBatis 事务，文件系统使用可控替身。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="DOCUMIND_TEST_JDBC_URL", matches=".+")
class KnowledgeResourceLifecycleTest {
    final String schema="kb1214_"+UUID.randomUUID().toString().replace("-", "");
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
    KnowledgeDocumentServiceImpl service;
    com.documind.doc.parser.TikaDocumentParser parser;
    com.documind.repository.embedding.ChunkEmbeddingService embeddings;
    KnowledgeBaseServiceImpl baseService;
    KnowledgeBaseInitializer initializer;
    com.documind.repository.vector.VectorStoreAdmin vectorAdmin;
    com.documind.repository.embedding.EmbeddingModelRegistry models;
    com.documind.foundation.mq.producer.MessageQueueProducer queue;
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
        vectorAdmin=mock(com.documind.repository.vector.VectorStoreAdmin.class);
        models=mock(com.documind.repository.embedding.EmbeddingModelRegistry.class);
        initializer=proxy(new KnowledgeBaseInitializer(jdbc,bases,files,vectorAdmin,models,props));
        queue=mock(com.documind.foundation.mq.producer.MessageQueueProducer.class);
        baseService=proxy(new KnowledgeBaseServiceImpl(bases,documents,queue,models,initializer,tx,
                mock(com.documind.kb.service.KnowledgeGraphSyncService.class)));
        org.springframework.test.util.ReflectionTestUtils.setField(baseService,"cleanupTopic","cleanup");
        var chunks=mock(com.documind.kb.service.KnowledgeChunkService.class);
        doAnswer(call -> { jdbc.update("UPDATE t_knowledge_chunk SET deleted=1 WHERE doc_id=?",(String)call.getArgument(0)); return null; }).when(chunks).deleteByDocId(anyString());
        parser=mock(com.documind.doc.parser.TikaDocumentParser.class);
        embeddings=mock(com.documind.repository.embedding.ChunkEmbeddingService.class);
        service=proxy(new KnowledgeDocumentServiceImpl(bases,documents,session.getMapper(KnowledgeDocumentChunkLogMapper.class),
                session.getMapper(KnowledgeDocumentScheduleMapper.class),files,mock(RemoteFileFetcher.class),queue,chunks,
                parser,new com.documind.doc.chunk.blockaware.DocumentChunkingService(new ObjectMapper()),
                embeddings,null,writer,tasks,
                new com.documind.repository.vector.config.RagVectorProperties(),new PgVectorStoreService(jdbc,new ObjectMapper()),
                new KnowledgeDocumentScheduleService(session.getMapper(KnowledgeDocumentScheduleMapper.class),props),cleanup,states,tx,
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
        objects.clear(); objects.add("space/old"); reset(files,vectorAdmin,models,queue,parser,embeddings);
        var candidate=new com.documind.repository.embedding.config.AiModelProperties.ModelCandidate();
        candidate.setId("test-model"); candidate.setDimension(3);
        when(models.resolve(anyString())).thenReturn(new com.documind.repository.embedding.EmbeddingModelRegistry.ResolvedModel(candidate,null));
        doAnswer(call -> {
            var action=(java.util.function.Consumer<Object>)call.getArgument(4);
            new TransactionTemplate(tx).executeWithoutResult(status -> action.accept(null)); return null;
        }).when(queue).sendInTransaction(anyString(),anyString(),anyString(),any(),any());
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(),"PUT 不能占数据库事务");
            String key=call.getArgument(0); objects.add(key);
            return com.documind.repository.storage.dto.StoredFileDTO.builder().url(key).originalFilename("new.txt").detectedType("text/plain").size(3L).build();
        }).when(files).uploadAtKey(anyString(),any(),anyLong(),anyString(),nullable(String.class));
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

    com.documind.kb.controller.dto.KnowledgeDocumentUploadDTO uploadRequest() {
        var request=new com.documind.kb.controller.dto.KnowledgeDocumentUploadDTO();
        request.setSourceType("file"); request.setProcessMode("chunk"); request.setChunkStrategy("fixed_size"); request.setChunkConfig("{}"); return request;
    }
    org.springframework.mock.web.MockMultipartFile file() { return new org.springframework.mock.web.MockMultipartFile("file","new.txt","text/plain",new byte[]{1,2,3}); }
    com.documind.kb.controller.dto.KnowledgeBaseCreateDTO createRequest() {
        var r=new com.documind.kb.controller.dto.KnowledgeBaseCreateDTO(); r.setName("New KB"); r.setCollectionName("newspace"); r.setEmbeddingModel("test-model"); return r;
    }
    @Test void deleteCommitsBeforePhysicalFileRemovalAndKeepsTerminalAuditLogs() {
        var started=begin(); var event=accept(started);
        service.delete("doc");
        assertNull(documents.selectById("doc")); assertTrue(objects.contains("space/old"));
        assertEquals("failed",text("SELECT status FROM t_knowledge_document_chunk_log"));
        assertEquals("failed",text("SELECT status FROM t_knowledge_document_schedule_exec"));
        assertEquals(0,count("t_knowledge_document_schedule")); assertEquals(0,count("t_knowledge_vector"));
        assertEquals(1,cleanup.cleanDue()); assertFalse(objects.contains("space/old"));
        assertNull(tasks.claim(event)); assertEquals(0,cleanup.cleanDue());
    }
    @Test void deleteRollbackKeepsFileAndDoesNotLeakCleanupRecord() {
        new TransactionTemplate(tx).executeWithoutResult(status -> { service.delete("doc"); assertEquals(0,cleanup.cleanDue()); status.setRollbackOnly(); });
        assertOldVersion(); assertEquals(0,count("t_knowledge_file_cleanup"));
    }
    @Test void deleteFailureRetriesOnlyStorage() {
        service.delete("doc"); doThrow(new IllegalStateException("offline")).doNothing().when(files).deleteByUrl("space/old");
        assertEquals(0,cleanup.cleanDue()); assertTrue(text("SELECT last_error FROM t_knowledge_file_cleanup").contains("offline"));
        due(); assertEquals(1,cleanup.cleanDue()); assertEquals(0,cleanup.cleanDue());
    }
    @Test void deleteDuringDownloadEndsExecutionAndPreventsCandidateUpload() {
        var started=begin(); service.delete("doc");
        assertEquals("failed",text("SELECT status FROM t_knowledge_document_schedule_exec"));
        assertThrows(RuntimeException.class,() -> stage(started));
    }
    @Test void uploadSuccessPublishesReferenceAndClearsCandidateRecord() {
        var vo=service.upload("kb",uploadRequest(),file());
        assertNotNull(documents.selectById(vo.getId())); assertEquals(0,count("t_knowledge_file_cleanup"));
        assertEquals(0,cleanup.cleanDue()); assertTrue(objects.contains(vo.getFileUrl()));
    }
    @Test void uploadDatabaseFailureReclaimsCandidate() {
        jdbc.execute("ALTER TABLE t_knowledge_document ADD CONSTRAINT reject_upload CHECK (doc_name <> 'new.txt')");
        try { assertThrows(RuntimeException.class,() -> service.upload("kb",uploadRequest(),file()));
            assertEquals(1,count("t_knowledge_document")); assertEquals("pending",text("SELECT state FROM t_knowledge_file_cleanup"));
            assertEquals(1,cleanup.cleanDue()); assertEquals(Set.of("space/old"),objects);
        } finally { jdbc.execute("ALTER TABLE t_knowledge_document DROP CONSTRAINT reject_upload"); }
    }
    @Test void partialPutFailureIsTrackedBeforeStorageCall() {
        doAnswer(call -> { String key=call.getArgument(0); assertEquals(key,text("SELECT file_url FROM t_knowledge_file_cleanup")); objects.add(key); throw new IllegalStateException("PUT failed"); })
            .when(files).uploadAtKey(anyString(),any(),anyLong(),anyString(),nullable(String.class));
        assertThrows(RuntimeException.class,() -> service.upload("kb",uploadRequest(),file()));
        assertEquals(1,cleanup.cleanDue()); assertEquals(Set.of("space/old"),objects);
    }
    @Test void abandonedUploadWaitsForDeadlineAndTombstoneReclaimsLatePut() {
        String key=cleanup.stageUpload("upload-doc","space"); objects.add(key);
        assertEquals(0,cleanup.cleanDue());
        jdbc.update("UPDATE t_knowledge_file_cleanup SET deadline=CURRENT_TIMESTAMP-interval '1 second'");
        assertEquals(1,cleanup.cleanDue()); objects.add(key); due(); assertEquals(1,cleanup.cleanDue()); assertFalse(objects.contains(key));
    }
    @Test void nonReadyKnowledgeBaseRejectsUploadBeforeStorage() {
        jdbc.update("UPDATE t_knowledge_base SET init_status='failed'");
        assertThrows(RuntimeException.class,() -> service.upload("kb",uploadRequest(),file())); verify(files,never()).uploadAtKey(anyString(),any(),anyLong(),anyString(),any());
    }
    @Test void deletedCollectionCannotBeReusedAndNonEmptyBaseCannotBeDeleted() {
        assertThrows(RuntimeException.class,() -> baseService.delete("kb"));
        service.delete("doc"); baseService.delete("kb");
        var request=createRequest(); request.setCollectionName("space"); assertThrows(RuntimeException.class,() -> baseService.create(request));
    }
    @Test void uploadInFlightCannotCreateDocumentInDeletedKnowledgeBase() {
        service.delete("doc");
        doAnswer(call -> { baseService.delete("kb"); String key=call.getArgument(0); objects.add(key);
            return com.documind.repository.storage.dto.StoredFileDTO.builder().url(key).originalFilename("new.txt").detectedType("text/plain").size(3L).build();
        }).when(files).uploadAtKey(anyString(),any(),anyLong(),anyString(),nullable(String.class));
        assertThrows(RuntimeException.class,() -> service.upload("kb",uploadRequest(),file()));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_document WHERE deleted=0",Integer.class));
        cleanup.cleanDue(); assertEquals(Set.of(),objects);
    }
    @Test void initializationFailureKeepsReservedMetadataAndCanRetry() {
        doThrow(new IllegalStateException("index unavailable")).doNothing().when(vectorAdmin).ensureVectorSpace(any());
        String id=baseService.create(createRequest());
        assertEquals("failed",bases.selectById(id).getInitStatus()); assertTrue(bases.selectById(id).getInitError().contains("index unavailable"));
        assertEquals(1,bases.countReservedCollection("newspace"));
        jdbc.update("UPDATE t_knowledge_base SET next_init_time=CURRENT_TIMESTAMP-interval '1 second' WHERE id=?",id);
        initializer.initialize(id); assertEquals("ready",bases.selectById(id).getInitStatus()); assertNull(bases.selectById(id).getInitError());
        initializer.initialize(id); verify(vectorAdmin,times(2)).ensureVectorSpace(any());
    }
    @Test void initializationDoesNotHoldDatabaseTransactionOrAllowConcurrentDeletion() {
        doAnswer(call -> { assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            String id=text("SELECT id FROM t_knowledge_base WHERE collection_name='newspace'");
            assertThrows(RuntimeException.class,() -> baseService.delete(id)); return null;
        }).when(files).createKnowledgeSpace("newspace");
        String id=baseService.create(createRequest()); assertEquals("ready",bases.selectById(id).getInitStatus());
    }
    @Test void crashedInitializationCanBeReclaimedWhenItsDeadlineExpires() {
        jdbc.update("UPDATE t_knowledge_base SET init_status='initializing',next_init_time=CURRENT_TIMESTAMP+interval '1 minute'");
        initializer.initialize("kb"); verifyNoInteractions(vectorAdmin);
        jdbc.update("UPDATE t_knowledge_base SET next_init_time=CURRENT_TIMESTAMP-interval '1 second'");
        initializer.initialize("kb"); assertEquals("ready",bases.selectById("kb").getInitStatus());
    }
    @Test void migrationIsIdempotent() {
        var migration=new ResourceDatabasePopulator(new FileSystemResource("../../docs/database/migrations/20261028_kb_resource_lifecycle.sql"));
        migration.execute(source); migration.execute(source); assertEquals("ready",bases.selectById("kb").getInitStatus());
    }
    @Test void unsupportedTypeIsRejectedBeforePutAndCandidateCanBeReclaimed() throws Exception {
        when(parser.detectSupportedType(any())).thenThrow(new IllegalStateException("不支持图片"));
        assertThrows(RuntimeException.class,() -> service.upload("kb",uploadRequest(),file()));
        verify(files,never()).uploadAtKey(anyString(),any(),anyLong(),anyString(),any());
        assertEquals(1,cleanup.cleanDue()); assertEquals(Set.of("space/old"),objects);
    }
    @Test void realMimeDeterminesFileTypeInsteadOfMisleadingExtension() throws Exception {
        when(parser.detectSupportedType(any())).thenReturn("text/plain");
        doAnswer(call -> {
            String key=call.getArgument(0); objects.add(key);
            return com.documind.repository.storage.dto.StoredFileDTO.builder().url(key).originalFilename("fake.pdf").detectedType(call.getArgument(4)).size(3L).build();
        }).when(files).uploadAtKey(anyString(),any(),anyLong(),anyString(),anyString());
        var misleading=new org.springframework.mock.web.MockMultipartFile("file","fake.pdf","application/pdf","abc".getBytes());
        var result=service.upload("kb",uploadRequest(),misleading);
        assertEquals("fake.pdf",result.getDocName()); assertEquals("txt",result.getFileType());
    }

    KnowledgeDocumentChunkEvent startDiagnosticTask() {
        var event=tasks.prepare("doc","system"); tasks.accept(event); return event;
    }
    @Test void parseFailurePersistsStageAndElapsedTime() throws Exception {
        when(files.openStream("space/old")).thenReturn(new java.io.ByteArrayInputStream(new byte[0]));
        when(parser.parse(any(),anyString())).thenThrow(new IllegalStateException("parse failed"));
        assertFalse(service.executeChunk(startDiagnosticTask()));
        assertEquals("extract",text("SELECT stage FROM t_knowledge_document_chunk_log"));
        assertNotNull(text("SELECT extract_duration::text FROM t_knowledge_document_chunk_log"));
        assertEquals("failed",text("SELECT status FROM t_knowledge_document_chunk_log")); assertOldVersion();
    }
    @Test void modelFailurePreservesCompletedStagesAndRedactsCredentials() throws Exception {
        when(files.openStream("space/old")).thenReturn(new java.io.ByteArrayInputStream(new byte[0]));
        when(parser.parse(any(),anyString())).thenReturn("new text");
        when(embeddings.embedChunks(anyList(),anyString(),anyInt())).thenThrow(new IllegalStateException("token=secret https://example.test/file?password=secret"));
        assertFalse(service.executeChunk(startDiagnosticTask()));
        assertEquals("embed",text("SELECT stage FROM t_knowledge_document_chunk_log"));
        for(String column:List.of("extract_duration","chunk_duration","embed_duration")) assertNotNull(text("SELECT "+column+"::text FROM t_knowledge_document_chunk_log"));
        assertFalse(text("SELECT error_message FROM t_knowledge_document_chunk_log").contains("secret")); assertOldVersion();
    }
    @Test void databaseFailureRollsBackIndexButRetainsDiagnosticTiming() throws Exception {
        when(files.openStream("space/old")).thenReturn(new java.io.ByteArrayInputStream(new byte[0]));
        when(parser.parse(any(),anyString())).thenReturn("new text");
        when(embeddings.embedChunks(anyList(),anyString(),anyInt())).thenAnswer(call -> {
            java.util.List<com.documind.repository.embedding.ChunkEmbeddingService.ChunkItem> items=call.getArgument(0);
            return items.stream().map(item -> new VectorChunk(item.chunkId(),item.index(),item.content(),item.metadata(),new float[]{1,0,0})).toList();
        });
        jdbc.execute("ALTER TABLE t_knowledge_vector ADD CONSTRAINT reject_diagnostic CHECK (content<>'new text')");
        try {
            assertFalse(service.executeChunk(startDiagnosticTask()));
            assertEquals("persist",text("SELECT stage FROM t_knowledge_document_chunk_log"));
            assertNotNull(text("SELECT persist_duration::text FROM t_knowledge_document_chunk_log"));
            assertEquals("failed",text("SELECT status FROM t_knowledge_document_chunk_log")); assertOldVersion();
        } finally { jdbc.execute("ALTER TABLE t_knowledge_vector DROP CONSTRAINT reject_diagnostic"); }
    }
    @Test void logRetentionDeletesOnlyExpiredTerminalRecords() {
        begin();
        jdbc.update("INSERT INTO t_knowledge_document_chunk_log(id,doc_id,status,start_time,end_time) VALUES ('expired','doc','failed',CURRENT_TIMESTAMP-interval '100 days',CURRENT_TIMESTAMP-interval '100 days')");
        jdbc.update("INSERT INTO t_knowledge_document_chunk_log(id,doc_id,status,start_time,end_time) VALUES ('active','doc','running',CURRENT_TIMESTAMP-interval '100 days',NULL)");
        jdbc.update("INSERT INTO t_knowledge_document_chunk_log(id,doc_id,status,start_time,end_time) VALUES ('recent','doc','success',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        new KnowledgeLogRetentionJob(jdbc,90).clean();
        assertEquals(2,count("t_knowledge_document_chunk_log")); assertEquals("running",text("SELECT status FROM t_knowledge_document_schedule_exec"));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_document_chunk_log WHERE id='expired'",Integer.class));
    }
    @Test void diagnosticMigrationCanRunTwice() {
        var migration=new ResourceDatabasePopulator(new FileSystemResource("../../docs/database/migrations/20261028_kb_diagnostic_stage.sql"));
        migration.execute(source); migration.execute(source);
        assertNotNull(jdbc.queryForObject("SELECT column_name FROM information_schema.columns WHERE table_schema=? AND table_name='t_knowledge_document_chunk_log' AND column_name='stage'",String.class,schema));
    }

    @Test void crashedWorkerRecoveryKeepsCompletedPhaseCheckpoints() throws Exception {
        when(files.openStream("space/old")).thenReturn(new java.io.ByteArrayInputStream(new byte[0]));
        when(parser.parse(any(),anyString())).thenReturn("new text");
        when(embeddings.embedChunks(anyList(),anyString(),anyInt())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            jdbc.update("UPDATE t_knowledge_document_chunk_log SET deadline=CURRENT_TIMESTAMP-interval '1 second'");
            assertEquals(1,tasks.recoverExpired()); throw new IllegalStateException("worker disconnected");
        });
        assertFalse(service.executeChunk(startDiagnosticTask()));
        assertEquals("embed",text("SELECT stage FROM t_knowledge_document_chunk_log"));
        assertNotNull(text("SELECT extract_duration::text FROM t_knowledge_document_chunk_log"));
        assertNotNull(text("SELECT chunk_duration::text FROM t_knowledge_document_chunk_log")); assertOldVersion();
    }

    @Test void sharedCatalogExcludesUninitializedAndDeletedKnowledgeBases() {
        var catalog = new DefaultKnowledgeBaseCatalog(bases);
        jdbc.update("INSERT INTO t_knowledge_base(id,name,embedding_model,collection_name,created_by,init_status) VALUES ('failed-kb','Failed','test-model','failed-space','system','failed')");
        assertEquals(List.of("kb"), catalog.listReady().stream().map(com.documind.kb.service.KnowledgeBaseCatalog.Scope::id).toList());
        assertThrows(RuntimeException.class, () -> catalog.requireReady("failed-kb"));
        jdbc.update("UPDATE t_knowledge_base SET deleted=1 WHERE id='kb'");
        assertTrue(catalog.listReady().isEmpty()); assertThrows(RuntimeException.class, () -> catalog.requireReady("kb"));
    }

}
