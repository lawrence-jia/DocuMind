package com.documind.kb.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.core.MybatisXMLLanguageDriver;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.documind.foundation.context.LoginUser;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.database.MyMetaObjectHandler;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.controller.dto.*;
import com.documind.kb.dao.mapper.*;
import com.documind.kb.service.KnowledgeChunkService;
import com.documind.repository.embedding.ChunkEmbeddingService;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.vector.config.RagVectorProperties;
import com.documind.repository.vector.model.VectorChunk;
import com.documind.repository.vector.pg.PgVectorStoreService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 MyBatis + JdbcTemplate + pgvector 共用事务；外部模型、文件和 MQ 使用可控替身。
 * 随机 schema 隔离，不启动 Web、Redis、MQ，也不调用本地模型。
 *
 * <p>测试目标包括业务结果和事务边界：故意在向量 SQL 写入/删除阶段制造异常，
 * 确认关系表、向量表、文档计数共同回滚，而不只是验证某个 mock 方法曾被调用。
 * 模型替身可以在“计算向量”的时机执行另一次数据库修改，确定性重现陈旧结果写入风险。
 *
 * <p>需要显式设置 DOCUMIND_TEST_JDBC_URL 才运行；未配置时是跳过而非通过。
 * 测试 schema 随机命名并在结束后回收，public 仅用于查找已安装的 pgvector 类型。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "DOCUMIND_TEST_JDBC_URL", matches = ".+")
class KnowledgeChunkServiceIntegrationTest {
    private final String schema = "kb01_" + UUID.randomUUID().toString().replace("-", "");
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private KnowledgeChunkService service;
    private com.documind.kb.service.KnowledgeDocumentService documents;
    private String parsedText;
    private KnowledgeDocumentTaskService tasks;
    private KnowledgeDocumentScheduleService schedules;
    private com.documind.kb.service.KnowledgeBaseService bases;
    private com.documind.kb.schedule.ScheduleStateManager refreshStates;
    private KnowledgeDocumentMapper documentMapper;
    private com.documind.repository.storage.FileStorageService files;
    private com.documind.repository.storage.fetcher.RemoteFileFetcher remote;
    private DataSourceTransactionManager transactionManager;
    private PgVectorStoreService vectors;
    private KnowledgeDocumentAvailabilityService documentAvailability;
    private PgKnowledgeVectorSearchService search;
    // 每个用例可以切换模型行为；volatile 保证并发新增测试中的工作线程能看见最新替身。
    private volatile ModelAnswer answer;
    // 记录真实送入编排服务的文本，验证重建使用的是新正文，并发用例需要线程安全集合。
    private final List<List<String>> modelRequests = Collections.synchronizedList(new ArrayList<>());

    @FunctionalInterface
    interface ModelAnswer { List<List<Float>> apply(List<String> texts); }

    /**
     * 手工装配与生产路径相同的 Mapper、JdbcTemplate 和事务代理，隔离无关中间件。
     * 同一 dataSource 是这里验证跨 MyBatis/JDBC 回滚能力的关键条件。
     */
    @BeforeAll
    void setup() throws Exception {
        String url = System.getenv("DOCUMIND_TEST_JDBC_URL");
        String user = System.getenv().getOrDefault("DOCUMIND_TEST_DB_USER", "postgres");
        String password = System.getenv().getOrDefault("DOCUMIND_TEST_DB_PASSWORD", "postgres");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        // pgvector 扩展须预先安装；不在业务数据库中新增或变更扩展。
        assertEquals(1, admin.queryForObject("SELECT count(*) FROM pg_extension WHERE extname='vector'", Integer.class));
        admin.execute("CREATE SCHEMA " + schema);
        try {
            // search_path 优先命中本次测试的表；public 排在后面，仅用于解析 vector 扩展类型。
            var dataSource = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?")
                    + "currentSchema=" + schema + ",public", user, password);
            new ResourceDatabasePopulator(new ClassPathResource("kb01-schema.sql")).execute(dataSource);
            jdbc = new JdbcTemplate(dataSource);
            // 在向量落库阶段制造真实 SQL 异常，以验证双表及计数回滚。
            jdbc.execute("ALTER TABLE t_knowledge_vector ADD CONSTRAINT reject_vector CHECK (content <> 'reject-vector')");
            // CHECK 约束制造 INSERT/UPDATE 失败；触发器制造 DELETE 失败。
            // 两者都是真实 PostgreSQL 错误，事务管理器必须真实撤销之前的 Mapper 写入。
            jdbc.execute("CREATE FUNCTION " + schema + ".reject_vector_delete() RETURNS trigger AS $$ "
                    + "BEGIN IF OLD.content = 'reject-delete' THEN RAISE EXCEPTION 'delete failed'; END IF; "
                    + "RETURN OLD; END; $$ LANGUAGE plpgsql");
            jdbc.execute("CREATE TRIGGER reject_delete BEFORE DELETE ON t_knowledge_vector "
                    + "FOR EACH ROW EXECUTE FUNCTION " + schema + ".reject_vector_delete()");
            var configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            // 使用 MyBatis-Plus 语言驱动，并在注册 Mapper 前设置全局配置，
            // 确保字段填充、逻辑删除等行为与应用一致，避免测试绕开 ORM 的实际执行链。
            configuration.setDefaultScriptingLanguage(MybatisXMLLanguageDriver.class);
            var globalConfig = new GlobalConfig().setMetaObjectHandler(new MyMetaObjectHandler());
            globalConfig.setDbConfig(new GlobalConfig.DbConfig());
            GlobalConfigUtils.setGlobalConfig(configuration, globalConfig);
            configuration.addMapper(KnowledgeChunkMapper.class);
            configuration.addMapper(KnowledgeDocumentMapper.class);
            configuration.addMapper(KnowledgeBaseMapper.class);
            configuration.addMapper(KnowledgeDocumentChunkLogMapper.class);
            configuration.addMapper(KnowledgeDocumentScheduleMapper.class);
            configuration.addMapper(KnowledgeDocumentScheduleExecMapper.class);
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(dataSource);
            factory.setConfiguration(configuration);
            factory.setGlobalConfig(globalConfig);
            var session = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
            EmbeddingService model = new EmbeddingService() {
                public List<Float> embed(String text, String modelId) { return embedBatch(List.of(text), modelId).get(0); }
                public List<List<Float>> embedBatch(List<String> texts, String modelId) {
                    // 所有模型调用统一检查：不是只有某个测试恰好在事务外执行。
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive(),
                            "不能在数据库事务中等待模型");
                    assertEquals("test-model", modelId);
                    modelRequests.add(List.copyOf(texts));
                    return answer.apply(texts);
                }
            };
            var properties = new RagVectorProperties();
            properties.setDimension(3);
            vectors = new PgVectorStoreService(jdbc, new ObjectMapper());
            transactionManager = new DataSourceTransactionManager(dataSource);
            var target = new KnowledgeChunkServiceImpl(session.getMapper(KnowledgeChunkMapper.class),
                    session.getMapper(KnowledgeDocumentMapper.class), session.getMapper(KnowledgeBaseMapper.class),
                    vectors, new ChunkEmbeddingService(model), properties, transactionManager);
            // 直接 new Service 会绕开声明式事务，NOT_SUPPORTED 和 delete 的事务就失效了。
            // 用真实 Spring 代理读取注解，验证挂起外层事务及声明式回滚的实际效果。
            var proxy = new ProxyFactory(target);
            proxy.addAdvice(new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
            service = (KnowledgeChunkService) proxy.getProxy();
            schedules = new KnowledgeDocumentScheduleService(session.getMapper(KnowledgeDocumentScheduleMapper.class),
                    new com.documind.kb.config.KnowledgeScheduleProperties());
            var availabilityTarget = new KnowledgeDocumentAvailabilityService(
                    session.getMapper(KnowledgeDocumentMapper.class), session.getMapper(KnowledgeBaseMapper.class), schedules);
            var availabilityProxy = new ProxyFactory(availabilityTarget);
            availabilityProxy.addAdvice(new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
            documentAvailability = (KnowledgeDocumentAvailabilityService) availabilityProxy.getProxy();
            taskMapper = session.getMapper(KnowledgeDocumentChunkLogMapper.class);
            scheduleMapper = session.getMapper(KnowledgeDocumentScheduleMapper.class);
            scheduleExecMapper = session.getMapper(KnowledgeDocumentScheduleExecMapper.class);
            var cleanup = new com.documind.kb.schedule.KnowledgeFileCleanupService(jdbc,
                    org.mockito.Mockito.mock(com.documind.repository.storage.FileStorageService.class), transactionManager,
                    new com.documind.kb.config.KnowledgeScheduleProperties());
            var stateTarget = new com.documind.kb.schedule.ScheduleStateManager(scheduleMapper,scheduleExecMapper,
                    session.getMapper(KnowledgeDocumentMapper.class),new com.documind.kb.config.KnowledgeScheduleProperties(),cleanup);
            var stateProxy = new ProxyFactory(stateTarget);
            stateProxy.addAdvice(new TransactionInterceptor(transactionManager,new AnnotationTransactionAttributeSource()));
            refreshStates = (com.documind.kb.schedule.ScheduleStateManager) stateProxy.getProxy();
            var taskTarget = new KnowledgeDocumentTaskService(session.getMapper(KnowledgeDocumentMapper.class),
                    session.getMapper(KnowledgeDocumentChunkLogMapper.class), session.getMapper(KnowledgeDocumentScheduleMapper.class),
                    new com.documind.kb.config.KnowledgeScheduleProperties(), session.getMapper(KnowledgeBaseMapper.class), refreshStates);
            var taskProxy = new ProxyFactory(taskTarget);
            taskProxy.addAdvice(new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
            tasks = (KnowledgeDocumentTaskService) taskProxy.getProxy();
            var writerTarget = new KnowledgeDocumentIndexWriter(session.getMapper(KnowledgeDocumentMapper.class),
                    session.getMapper(KnowledgeChunkMapper.class), vectors, tasks, session.getMapper(KnowledgeBaseMapper.class),
                    org.mockito.Mockito.mock(com.documind.kb.service.KnowledgeGraphSyncService.class));
            var writerProxy = new ProxyFactory(writerTarget);
            writerProxy.addAdvice(new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
            files = org.mockito.Mockito.mock(com.documind.repository.storage.FileStorageService.class);
            remote = org.mockito.Mockito.mock(com.documind.repository.storage.fetcher.RemoteFileFetcher.class);
            documentMapper = session.getMapper(KnowledgeDocumentMapper.class);
            org.mockito.Mockito.when(files.openStream(org.mockito.ArgumentMatchers.anyString()))
                    .thenAnswer(invocation -> new java.io.ByteArrayInputStream(new byte[0]));
            var parser = org.mockito.Mockito.mock(com.documind.doc.parser.TikaDocumentParser.class);
            org.mockito.Mockito.when(parser.parse(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString()))
                    .thenAnswer(invocation -> {
                        if (parsedText == null) throw new IllegalStateException("parse failed");
                        return parsedText;
                    });
            var documentTarget = new KnowledgeDocumentServiceImpl(session.getMapper(KnowledgeBaseMapper.class),
                    session.getMapper(KnowledgeDocumentMapper.class), session.getMapper(KnowledgeDocumentChunkLogMapper.class),
                    session.getMapper(KnowledgeDocumentScheduleMapper.class), files, remote, null, service, parser,
                    new com.documind.doc.chunk.blockaware.DocumentChunkingService(new ObjectMapper()),
                    new ChunkEmbeddingService(model), documentAvailability,
                    (KnowledgeDocumentIndexWriter) writerProxy.getProxy(), tasks, properties, vectors, schedules, cleanup, refreshStates, transactionManager,
                    org.mockito.Mockito.mock(com.documind.kb.service.KnowledgeGraphSyncService.class));
            var documentProxy = new ProxyFactory(documentTarget);
            documentProxy.addAdvice(new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
            documents = (com.documind.kb.service.KnowledgeDocumentService) documentProxy.getProxy();
            var ai = new com.documind.repository.embedding.config.AiModelProperties();
            ai.getEmbedding().setDefaultModel("test-model");
            ai.getEmbedding().setCandidates(List.of(candidate("test-model"), candidate("other-model")));
            var client = org.mockito.Mockito.mock(com.documind.repository.embedding.EmbeddingClient.class);
            org.mockito.Mockito.when(client.provider()).thenReturn("test");
            var models = new com.documind.repository.embedding.EmbeddingModelRegistry(ai, properties, List.of(client));
            var queue = org.mockito.Mockito.mock(com.documind.foundation.mq.producer.MessageQueueProducer.class);
            org.mockito.Mockito.doAnswer(invocation -> {
                java.util.function.Consumer<Object> local = invocation.getArgument(4);
                new TransactionTemplate(transactionManager).executeWithoutResult(status -> local.accept(null));
                return null;
            }).when(queue).sendInTransaction(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
            var baseTarget = new KnowledgeBaseServiceImpl(session.getMapper(KnowledgeBaseMapper.class),
                    session.getMapper(KnowledgeDocumentMapper.class), queue, models,
                    new KnowledgeBaseInitializer(jdbc,session.getMapper(KnowledgeBaseMapper.class),files,
                    org.mockito.Mockito.mock(com.documind.repository.vector.VectorStoreAdmin.class),models,
                    new com.documind.kb.config.KnowledgeScheduleProperties()), transactionManager,
                    org.mockito.Mockito.mock(com.documind.kb.service.KnowledgeGraphSyncService.class));
            org.springframework.test.util.ReflectionTestUtils.setField(baseTarget, "cleanupTopic", "cleanup");
            var baseProxy = new ProxyFactory(baseTarget);
            baseProxy.addAdvice(new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
            bases = (com.documind.kb.service.KnowledgeBaseService) baseProxy.getProxy();
            search = new PgKnowledgeVectorSearchService(jdbc, properties);
        } catch (Exception | AssertionError e) {
            admin.execute("DROP SCHEMA " + schema + " CASCADE");
            throw e;
        }
    }

    /** 每个用例清空独立 schema 的数据并重置模型，避免依赖测试执行顺序。 */
    @BeforeEach
    void reset() {
        jdbc.execute("TRUNCATE " + schema + ".t_knowledge_file_cleanup, " + schema + ".t_knowledge_document_schedule_exec, " + schema + ".t_knowledge_document_schedule, " + schema + ".t_knowledge_document_chunk_log, " + schema + ".t_knowledge_vector, " + schema + ".t_knowledge_chunk, "
                + schema + ".t_knowledge_document, " + schema + ".t_knowledge_base");
        jdbc.update("INSERT INTO t_knowledge_base(id,name,embedding_model,collection_name,created_by) VALUES ('kb','test','test-model','space','tester')");
        jdbc.update("INSERT INTO t_knowledge_document(id,kb_id,doc_name,file_url,file_type,status,enabled,chunk_count,created_by) "
                + "VALUES ('doc','kb','manual.txt','test://manual','txt','success',1,0,'tester')");
        parsedText = "replacement";
        modelRequests.clear();
        // 第二维取正文长度：编辑测试除了核对 content，还能判断向量是否真的重新计算。
        answer = texts -> texts.stream().map(text -> List.of(1f, (float) text.length(), 0.5f)).toList();
        UserContext.set(LoginUser.builder().username("tester").build());
    }

    // UserContext 属于线程上下文，必须清理，不能把上个测试的操作人泄漏给后续用例。
    @AfterEach void clearContext() { UserContext.clear(); }
    @AfterAll void cleanup() { if (admin != null) admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"); }

    private KnowledgeChunkCreateRequest createRequest(String content) {
        var request = new KnowledgeChunkCreateRequest();
        request.setContent(content);
        return request;
    }
    private KnowledgeChunkUpdateRequest edit(String content) {
        var request = new KnowledgeChunkUpdateRequest(); request.setContent(content); return request;
    }
    private KnowledgeChunkBatchRequest batch(String... ids) {
        var request = new KnowledgeChunkBatchRequest(); request.setChunkIds(Arrays.asList(ids)); return request;
    }
    private String create(String content) { return service.create("doc", createRequest(content)).getId(); }
    // table 只使用测试代码中写死的表名，不接收请求参数；生产查询仍应绑定所有业务值。
    private int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class); }
    private int enabled(String id) { return jdbc.queryForObject("SELECT enabled FROM t_knowledge_chunk WHERE id=?", Integer.class, id); }
    private String content(String table, String id) { return jdbc.queryForObject("SELECT content FROM " + table + " WHERE id=?", String.class, id); }
    private int docCount() { return jdbc.queryForObject("SELECT chunk_count FROM t_knowledge_document WHERE id='doc'", Integer.class); }
    private VectorChunk vector(String id) { return new VectorChunk(id,0,"vector",Map.of(),new float[]{1,2,3}); }

    /** 新增成功必须同时得到正文、索引和准确计数，索引 ID/文档归属及向量维度也应正确。 */
    @Test void createWritesBothTablesAndCount() {
        String id = create("new text");
        assertEquals(1, count("t_knowledge_chunk"));
        assertEquals(1, docCount());
        assertEquals("new text", content("t_knowledge_vector", id));
        assertEquals("doc", jdbc.queryForObject("SELECT metadata->>'doc_id' FROM t_knowledge_vector WHERE id=?",String.class,id));
        assertEquals(3, jdbc.queryForObject("SELECT vector_dims(embedding) FROM t_knowledge_vector WHERE id=?",Integer.class,id));
    }

    /** 编辑启用块后，正文副本与向量第二维都变化，排除只改 content、没重算 embedding 的假修复。 */
    @Test void editingEnabledChunkReembedsNewContent() {
        String id = create("old");
        service.update("doc", id, edit("new content"));
        assertEquals("new content",content("t_knowledge_chunk",id));
        assertEquals("new content",content("t_knowledge_vector",id));
        assertEquals(List.of("new content"),modelRequests.get(1));
        assertEquals(11f,jdbc.queryForObject("SELECT (embedding::real[])[2] FROM t_knowledge_vector WHERE id=?",Float.class,id));
    }

    /** 禁用保留索引；禁用期间编辑仍更新向量，启用直接复用且不再次调用模型。 */
    @Test void disabledEditUpdatesRetainedVectorAndReenableReusesIt() {
        String id=create("old");
        service.enableChunk("doc",id,false);
        assertEquals(1,count("t_knowledge_vector"));
        assertTrue(search.search("space", new float[]{1,2,3},10).isEmpty());
        parsedText = "replacement";
        modelRequests.clear();
        service.update("doc",id,edit("latest"));
        assertEquals(List.of(List.of("latest")),modelRequests);
        assertEquals("latest",content("t_knowledge_vector",id));
        assertEquals(0,enabled(id));
        service.enableChunk("doc",id,true);
        assertEquals(1,modelRequests.size());
        assertEquals(id,search.search("space",new float[]{1,2,3},10).get(0).chunkId());
    }

    /** 频繁切换只写状态；向量行的 xmin 不变，证明没有删除、重插或更新。 */
    @Test void repeatedToggleReusesVectorWithoutModelCalls() {
        String id=create("reject-delete");
        String xmin=jdbc.queryForObject("SELECT xmin::text FROM t_knowledge_vector WHERE id=?",String.class,id);
        parsedText = "replacement";
        modelRequests.clear();
        answer=texts->{throw new IllegalStateException("model offline");};
        for(int i=0;i<5;i++) {
            service.enableChunk("doc",id,false);
            assertTrue(search.search("space",new float[]{1,2,3},10).isEmpty());
            service.enableChunk("doc",id,true);
            service.enableChunk("doc",id,true);
            assertEquals(1,search.search("space",new float[]{1,2,3},10).size());
        }
        assertTrue(modelRequests.isEmpty());
        assertEquals(xmin,jdbc.queryForObject("SELECT xmin::text FROM t_knowledge_vector WHERE id=?",String.class,id));
        assertEquals(1,count("t_knowledge_vector"));assertEquals(1,docCount());
    }

    /** 批量去重后仅切换状态；向量始终保留，检索结果跟随状态立即变化。 */
    @Test void batchDeduplicatesAndFiltersWithoutChangingVectors() {
        String a=create("a"), b=create("b");
        parsedText = "replacement";
        modelRequests.clear();
        service.batchToggleEnabled("doc",batch(a,b,a),false);
        assertEquals(2,count("t_knowledge_vector"));
        assertTrue(search.search("space",new float[]{1,2,3},10).isEmpty());
        service.batchToggleEnabled("doc",batch(a,b,a),true);
        assertEquals(2,search.search("space",new float[]{1,2,3},10).size());
        assertTrue(modelRequests.isEmpty());
        assertEquals(1,enabled(a));assertEquals(1,enabled(b));
    }

    /** 模型阶段主动失败，此时不应已经插入新块、更新旧正文或修改文档计数。 */
    @Test void modelFailureDoesNotChangeChunkVectorOrCount() {
        String id=create("old");
        answer=texts->{throw new IllegalStateException("model unavailable");};
        assertThrows(IllegalStateException.class,()->service.update("doc",id,edit("new")));
        assertThrows(IllegalStateException.class,()->create("another"));
        assertEquals("old",content("t_knowledge_chunk",id));
        assertEquals("old",content("t_knowledge_vector",id));
        assertEquals(1,docCount());
    }

    /** 模型成功后让向量 INSERT 触发 CHECK 约束失败，验证先前的分块 INSERT 被事务撤销。 */
    @Test void vectorInsertFailureRollsBackNewChunkAndCount() {
        assertThrows(RuntimeException.class,()->create("reject-vector"));
        assertEquals(0,count("t_knowledge_chunk")); assertEquals(0,docCount());
        assertEquals(0,count("t_knowledge_vector"));
    }

    /** 正文 UPDATE 之后让向量 upsert 失败，验证关系表没有留下新正文、索引也保持旧值。 */
    @Test void vectorUpdateFailureRollsBackNewBody() {
        String id=create("old");
        assertThrows(RuntimeException.class,()->service.update("doc",id,edit("reject-vector")));
        assertEquals("old",content("t_knowledge_chunk",id));
        assertEquals("old",content("t_knowledge_vector",id));
    }

    /** 第二个状态更新被约束拒绝时，第一个状态更新也回滚，保留向量无需改动。 */
    @Test void failureOnSecondBatchStateRollsBackWholeBatch() {
        String a=create("good"), b=create("also good");
        service.batchToggleEnabled("doc",batch(a,b),false);
        String second=a.compareTo(b)<0?b:a;
        jdbc.execute("ALTER TABLE t_knowledge_chunk ADD CONSTRAINT reject_enable CHECK (id <> '"+second+"' OR enabled=0)");
        try {
            assertThrows(RuntimeException.class,()->service.batchToggleEnabled("doc",batch(a,b),true));
            assertEquals(0,enabled(a));assertEquals(0,enabled(b));
            assertEquals(2,count("t_knowledge_vector"));
        } finally { jdbc.execute("ALTER TABLE t_knowledge_chunk DROP CONSTRAINT reject_enable"); }
    }

    /** 模型回调中直接修改数据库，模拟另一请求抢先编辑；当前请求不得覆盖该修改。 */
    @Test void concurrentEditDuringEmbeddingRejectsStaleResult() {
        String id=create("old");
        answer=texts->{jdbc.update("UPDATE t_knowledge_chunk SET content='other edit' WHERE id=?",id);return List.of(List.of(1f,2f,3f));};
        assertThrows(ClientException.class,()->service.update("doc",id,edit("stale edit")));
        assertEquals("other edit",content("t_knowledge_chunk",id));
        assertEquals("old",content("t_knowledge_vector",id));
    }

    /** 模型计算期间分块被逻辑删除，复查必须拒绝重新写回，不能用旧快照复活记录。 */
    @Test void concurrentDeleteDuringEmbeddingRejectsStaleResult() {
        String id=create("old");
        answer=texts->{jdbc.update("UPDATE t_knowledge_chunk SET deleted=1 WHERE id=?",id);return List.of(List.of(1f,2f,3f));};
        assertThrows(ClientException.class,()->service.update("doc",id,edit("stale")));
        assertEquals("old",content("t_knowledge_vector",id));
    }

    /** 分别模拟文档被禁用和知识库模型被切换，确认旧上下文算出的向量无法继续落库。 */
    @Test void changedDocumentOrModelDuringEmbeddingRejectsWrite() {
        String id=create("old");
        answer=texts->{jdbc.update("UPDATE t_knowledge_document SET enabled=0 WHERE id='doc'");return List.of(List.of(1f,2f,3f));};
        assertThrows(ClientException.class,()->service.update("doc",id,edit("stale")));
        jdbc.update("UPDATE t_knowledge_document SET enabled=1 WHERE id='doc'");
        answer=texts->{jdbc.update("UPDATE t_knowledge_base SET embedding_model='other' WHERE id='kb'");return List.of(List.of(1f,2f,3f));};
        assertThrows(ClientException.class,()->service.update("doc",id,edit("stale")));
        assertEquals("old",content("t_knowledge_chunk",id));
    }

    /** 同一文档显式重复序号和负数序号都被拒绝，失败操作不应额外增加文档计数。 */
    @Test void duplicateExplicitIndexAndInvalidIndexAreRejected() {
        var request=createRequest("a"); request.setIndex(2);
        service.create("doc",request);
        assertThrows(ClientException.class,()->service.create("doc",request));
        request.setIndex(-1);
        assertThrows(ClientException.class,()->service.create("doc",request));
        assertEquals(1,docCount());
    }

    /** 屏障让两个请求都先读到相同基线、完成模型计算，再竞争写入，检验行锁下的序号分配。 */
    @Test void concurrentCreatesAllocateDifferentIndexesAndAccurateCount() throws Exception {
        // 不靠 sleep 碰运气：双方到达模型回调后才同时放行，稳定制造并发窗口。
        CyclicBarrier barrier=new CyclicBarrier(2);
        answer=texts->{
            try {barrier.await(10,TimeUnit.SECONDS);} catch(Exception e){throw new RuntimeException(e);}
            return List.of(List.of(1f,2f,3f));
        };
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            Callable<String> task=()->{
                // 线程池不依赖主测试线程的上下文传播，显式设置并在 finally 清理操作人。
                UserContext.set(LoginUser.builder().username("tester").build());
                try{return create("parallel");}finally{UserContext.clear();}
            };
            Future<String> a=pool.submit(task), b=pool.submit(task);
            assertNotEquals(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS));
            assertEquals(List.of(0,1),jdbc.queryForList("SELECT chunk_index FROM t_knowledge_chunk ORDER BY chunk_index",Integer.class));
            assertEquals(2,docCount());assertEquals(2,count("t_knowledge_vector"));
        } finally {pool.shutdownNow();}
    }

    /** 空 ID、不存在 ID、归属其他文档的 ID 都不能导致批量部分写入。 */
    @Test void invalidIdsAndCrossDocumentBatchDoNotChangeData() {
        String id=create("a");
        assertThrows(ClientException.class,()->service.batchToggleEnabled("doc",batch(id,null),false));
        assertThrows(ClientException.class,()->service.batchToggleEnabled("doc",batch(id,"missing"),false));
        jdbc.update("INSERT INTO t_knowledge_document(id,kb_id,doc_name,file_url,file_type,created_by) VALUES ('other','kb','other','test://other','txt','tester')");
        jdbc.update("UPDATE t_knowledge_chunk SET doc_id='other' WHERE id=?",id);
        assertThrows(ClientException.class,()->service.batchToggleEnabled("doc",batch(id),false));
        assertEquals(1,enabled(id));assertEquals(1,count("t_knowledge_vector"));
    }

    /** 文档总开关关闭时仍可修改块个人选择和正文；检索始终不返回。 */
    @Test void disabledDocumentAllowsPersonalChoiceAndIndexedEdit() {
        String id=create("a");
        documentAvailability.setEnabled("doc",false);
        service.enableChunk("doc",id,false);
        service.enableChunk("doc",id,true);
        service.update("doc",id,edit("disabled edit"));
        assertEquals(1,count("t_knowledge_vector"));
        assertEquals("disabled edit",content("t_knowledge_vector",id));
        assertTrue(search.search("space",new float[]{1,2,3},10).isEmpty());
        int calls=modelRequests.size();
        documentAvailability.setEnabled("doc",true);
        assertEquals(calls,modelRequests.size());
        assertEquals("disabled edit",search.search("space",new float[]{1,2,3},10).get(0).content());
    }

    /** 文档正在自动处理时，人工新增、编辑和启停均应被状态检查拒绝。 */
    @Test void runningDocumentRejectsMaintenance() {
        String id=create("a");
        jdbc.update("UPDATE t_knowledge_document SET status='running' WHERE id='doc'");
        assertThrows(ClientException.class,()->create("b"));
        assertThrows(ClientException.class,()->service.update("doc",id,edit("b")));
        assertThrows(ClientException.class,()->service.enableChunk("doc",id,false));
    }

    /** 既有删除行为回归：删除块后减少文档计数并清理向量。 */
    @Test void deleteMaintainsCountAndRemovesVector() {
        String id=create("a");
        service.delete("doc",id);
        assertEquals(0,docCount());assertEquals(0,count("t_knowledge_vector"));
    }

    /** 错误 Collection 不能删除有效向量；同 ID 的 upsert 也不能迁移空间或文档归属。 */
    @Test void vectorStoreCannotDeleteOrMoveAnotherCollection() {
        String id=create("a");
        vectors.deleteChunkById("wrong-space",id);
        vectors.deleteChunksByIds("wrong-space",List.of(id));
        assertEquals(1,count("t_knowledge_vector"));
        assertThrows(RuntimeException.class,()->vectors.updateChunk("wrong-space","doc",vector(id)));
        assertThrows(RuntimeException.class,()->vectors.updateChunk("space","other-doc",vector(id)));
        assertEquals("a",content("t_knowledge_vector",id));
    }

    /** 模型响应维度不匹配时在编排层失败，数据库中不能先留下正文或计数。 */
    @Test void wrongDimensionIsRejectedBeforeWrites() {
        answer=texts->List.of(List.of(1f,2f));
        assertThrows(RuntimeException.class,()->create("a"));
        assertEquals(0,count("t_knowledge_chunk"));assertEquals(0,docCount());
    }

    /** 显式创建调用方事务，验证代理进入维护方法时将其挂起，方法结束后再恢复调用方事务。 */
    @Test void enclosingTransactionIsSuspendedDuringModelCall() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            create("outside caller transaction");
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
        });
        assertEquals(1,count("t_knowledge_vector"));
    }

    /** 模型完全不可用也可以批量启停，证明纯状态操作不依赖 Embedding。 */
    @Test void batchToggleWorksWhenModelOffline() {
        String a=create("a"),b=create("b");
        parsedText = "replacement";
        modelRequests.clear();
        answer=texts->{throw new IllegalStateException("model failed");};
        service.batchToggleEnabled("doc",batch(a,b),false);
        service.batchToggleEnabled("doc",batch(a,b),true);
        assertEquals(1,enabled(a));assertEquals(1,enabled(b));
        assertEquals(2,count("t_knowledge_vector"));assertTrue(modelRequests.isEmpty());
    }

    /** 501 个相同 ID 实际只有一个目标，应允许；501 个不同 ID 必须触发数量上限。 */
    @Test void batchLimitIsCheckedAfterDeduplication() {
        String id=create("a");
        var request=new KnowledgeChunkBatchRequest();
        request.setChunkIds(Collections.nCopies(501,id));
        service.batchToggleEnabled("doc",request,false);
        assertEquals(0,enabled(id));
        request.setChunkIds(java.util.stream.IntStream.range(0,501).mapToObj(i->"id"+i).toList());
        assertThrows(ClientException.class,()->service.batchToggleEnabled("doc",request,true));
    }

    /** 前端指定已占用主键时，数据库拒绝新增；原有块、原有索引和计数均不得被覆盖。 */
    @Test void duplicateRequestedIdRollsBackWithoutChangingExistingChunk() {
        String id=create("original");
        var request=createRequest("another");request.setChunkId(id);
        assertThrows(RuntimeException.class,()->service.create("doc",request));
        assertEquals(1,docCount());assertEquals(1,count("t_knowledge_vector"));
        assertEquals("original",content("t_knowledge_chunk",id));
    }

    /** 向量表的删除触发器会拒绝删除，但禁用应成功，证明没有误调用清理逻辑。 */
    @Test void disableDoesNotAttemptVectorDeletion() {
        String id=create("reject-delete");
        service.enableChunk("doc",id,false);
        assertEquals(0,enabled(id));assertEquals(1,count("t_knowledge_vector"));
        assertTrue(search.search("space",new float[]{1,2,3},10).isEmpty());
    }

    /** 通过 Spring 代理调用 delete，向量删除失败必须同时撤销逻辑删除和计数减少。 */
    @Test void vectorDeleteFailureRollsBackLogicalDeleteAndCount() {
        String id=create("reject-delete");
        assertThrows(RuntimeException.class,()->service.delete("doc",id));
        assertEquals(0,jdbc.queryForObject("SELECT deleted FROM t_knowledge_chunk WHERE id=?",Integer.class,id));
        assertEquals(1,docCount());assertEquals(1,count("t_knowledge_vector"));
    }

    /** 文档总开关不覆盖 B 的个人禁用选择，向量及模型调用次数在来回切换时不变。 */
    @Test void documentTogglePreservesChunkChoicesAndVectors() {
        String a=create("a"),b=create("b"),c=create("c");
        service.enableChunk("doc",b,false);
        parsedText = "replacement";
        modelRequests.clear();
        answer=texts->{throw new IllegalStateException("offline");};
        for(int i=0;i<3;i++) {
            documentAvailability.setEnabled("doc",false);
            assertEquals(1,enabled(a));assertEquals(0,enabled(b));assertEquals(1,enabled(c));
            assertEquals(3,count("t_knowledge_vector"));
            assertTrue(search.search("space",new float[]{1,2,3},10).isEmpty());
            documentAvailability.setEnabled("doc",true);
            assertEquals(Set.of(a,c),new HashSet<>(search.search("space",new float[]{1,2,3},10)
                    .stream().map(hit->hit.chunkId()).toList()));
        }
        assertTrue(modelRequests.isEmpty());assertEquals(3,docCount());
    }

    /** 禁用时可修改个人选择，但恢复文档不会擅自启用所有块。 */
    @Test void allPersonallyDisabledChunksStayDisabledAfterDocumentReenable() {
        String a=create("a"),b=create("b");
        service.batchToggleEnabled("doc",batch(a,b),false);
        documentAvailability.setEnabled("doc",false);
        documentAvailability.setEnabled("doc",true);
        assertEquals(0,enabled(a));assertEquals(0,enabled(b));
        assertEquals(2,count("t_knowledge_vector"));
        assertTrue(search.search("space",new float[]{1,2,3},10).isEmpty());
    }

    /** 历史缺失向量不在切换时静默计算，通过显式保存正文修复。 */
    @Test void missingLegacyVectorNeedsExplicitEditNotToggle() {
        String id=create("legacy");
        jdbc.update("DELETE FROM t_knowledge_vector WHERE id=?",id);
        parsedText = "replacement";
        modelRequests.clear();
        service.enableChunk("doc",id,false);service.enableChunk("doc",id,true);
        documentAvailability.setEnabled("doc",false);documentAvailability.setEnabled("doc",true);
        assertTrue(modelRequests.isEmpty());assertEquals(0,count("t_knowledge_vector"));
        service.update("doc",id,edit("legacy"));
        assertEquals(1,modelRequests.size());
        assertEquals(id,search.search("space",new float[]{1,2,3},1).get(0).chunkId());
    }

    /** 无向量、无分块的 pending 文档允许切换，启用不会自动触发解析或模型。 */
    @Test void emptyPendingDocumentCanToggleWithoutModel() {
        jdbc.update("UPDATE t_knowledge_document SET status='pending' WHERE id='doc'");
        documentAvailability.setEnabled("doc",false);
        documentAvailability.setEnabled("doc",true);
        assertEquals(1,jdbc.queryForObject("SELECT enabled FROM t_knowledge_document WHERE id='doc'",Integer.class));
        assertTrue(modelRequests.isEmpty());assertEquals(0,count("t_knowledge_vector"));
    }

    /** 与已有处理任务互斥；同状态重复请求也不能绕过 running 校验。 */
    @Test void runningDocumentRejectsBothToggleDirections() {
        String id=create("a");
        jdbc.update("UPDATE t_knowledge_document SET status='running' WHERE id='doc'");
        assertThrows(ClientException.class,()->documentAvailability.setEnabled("doc",false));
        assertThrows(ClientException.class,()->documentAvailability.setEnabled("doc",true));
        assertEquals(1,enabled(id));assertEquals(1,count("t_knowledge_vector"));
    }

    /** 非法/已删除资源不能通过开关重新出现。 */
    @Test void documentToggleRejectsMissingDocumentAndDeletedKb() {
        assertThrows(ClientException.class,()->documentAvailability.setEnabled("missing",true));
        jdbc.update("UPDATE t_knowledge_base SET deleted=1 WHERE id='kb'");
        assertThrows(ClientException.class,()->documentAvailability.setEnabled("doc",false));
        assertEquals(1,jdbc.queryForObject("SELECT enabled FROM t_knowledge_document WHERE id='doc'",Integer.class));
    }

    /** 真正提交文档开关的请求发生在模型回调中，人工编辑必须在复查时拒绝旧快照。 */
    @Test void documentToggleDuringEmbeddingRejectsStaleEdit() {
        String id=create("original");
        answer=texts->{documentAvailability.setEnabled("doc",false);return List.of(List.of(1f,2f,3f));};
        assertThrows(ClientException.class,()->service.update("doc",id,edit("stale")));
        assertEquals("original",content("t_knowledge_chunk",id));
        assertEquals("original",content("t_knowledge_vector",id));
        assertTrue(search.search("space",new float[]{1,2,3},10).isEmpty());
    }

    /** 禁用块编辑也必须双写回滚，不能让保留向量变成过期版本。 */
    @Test void disabledChunkEditFailurePreservesBothOldVersions() {
        String id=create("old");service.enableChunk("doc",id,false);
        assertThrows(RuntimeException.class,()->service.update("doc",id,edit("reject-vector")));
        assertEquals(0,enabled(id));
        assertEquals("old",content("t_knowledge_chunk",id));assertEquals("old",content("t_knowledge_vector",id));
    }

    /** 模型调用失败时禁用块正文不能先提交，后续启用仍可直接使用旧向量。 */
    @Test void disabledEditModelFailureLeavesReusableOldVector() {
        String id=create("old");service.enableChunk("doc",id,false);
        answer=texts->{throw new IllegalStateException("offline");};
        assertThrows(IllegalStateException.class,()->service.update("doc",id,edit("new")));
        service.enableChunk("doc",id,true);
        assertEquals("old",search.search("space",new float[]{1,2,3},10).get(0).content());
    }

    /** 过滤必须先于 TopK，最相似的禁用块不能挤占有效分块名额。 */
    @Test void searchFiltersBeforeLimitAndReturnsAvailableTopK() {
        String hidden=create("hidden"),first=create("first"),second=create("second");
        jdbc.update("UPDATE t_knowledge_vector SET embedding='[1,0,0]' WHERE id=?",hidden);
        jdbc.update("UPDATE t_knowledge_vector SET embedding='[1,1,0]' WHERE id=?",first);
        jdbc.update("UPDATE t_knowledge_vector SET embedding='[1,2,0]' WHERE id=?",second);
        service.enableChunk("doc",hidden,false);
        var hits = search.search("space",new float[]{1,0,0},2);
        assertEquals(List.of(first,second), hits.stream().map(hit->hit.chunkId()).toList());
        assertEquals("manual.txt", hits.get(0).docName());
        assertEquals("txt", hits.get(0).fileType());
        assertEquals(3,count("t_knowledge_vector"));
    }

    /** 逻辑删除块、逻辑删除文档、逻辑删除知识库都应在查询处兜底排除残留向量。 */
    @Test void searchExcludesSoftDeletedResources() {
        String id=create("a");
        jdbc.update("UPDATE t_knowledge_chunk SET deleted=1 WHERE id=?",id);
        assertTrue(search.search("space",new float[]{1,2,3},10).isEmpty());
        jdbc.update("UPDATE t_knowledge_chunk SET deleted=0 WHERE id=?",id);
        jdbc.update("UPDATE t_knowledge_document SET deleted=1 WHERE id='doc'");
        assertTrue(search.search("space",new float[]{1,2,3},10).isEmpty());
        jdbc.update("UPDATE t_knowledge_document SET deleted=0 WHERE id='doc'");
        jdbc.update("UPDATE t_knowledge_base SET deleted=1 WHERE id='kb'");
        assertTrue(search.search("space",new float[]{1,2,3},10).isEmpty());
        assertEquals(1,count("t_knowledge_vector"));
    }

    /** 正文与向量正文不一致或元数据归属错误时，不召回历史脏索引。 */
    @Test void searchExcludesStaleOrMisattributedVectors() {
        String id=create("a");
        jdbc.update("UPDATE t_knowledge_vector SET content='stale' WHERE id=?",id);
        assertTrue(search.search("space",new float[]{1,2,3},10).isEmpty());
        jdbc.update("UPDATE t_knowledge_vector SET content='a',metadata='{\"doc_id\":\"wrong\"}'::jsonb WHERE id=?",id);
        assertTrue(search.search("space",new float[]{1,2,3},10).isEmpty());
    }

    /** 查询空间与实际知识库必须吻合；无分块来源的孤儿向量不能直接返回。 */
    @Test void searchExcludesOtherCollectionsAndOrphans() {
        String id=create("a");
        assertTrue(search.search("other-space",new float[]{1,2,3},10).isEmpty());
        jdbc.update("UPDATE t_knowledge_vector SET collection_name='wrong' WHERE id=?",id);
        assertTrue(search.search("wrong",new float[]{1,2,3},10).isEmpty());
        vectors.indexDocumentChunks("space","doc",List.of(vector("orphan")));
        assertTrue(search.search("space",new float[]{1,2,3},10).isEmpty());
    }

    /** 非法查询参数在执行 SQL 前拒绝，包括余弦距离无法正常表达的零向量。 */
    @Test void searchValidatesQueryVectorAndLimit() {
        assertThrows(ClientException.class,()->search.search(" ",new float[]{1,2,3},1));
        assertThrows(ClientException.class,()->search.search("space",null,1));
        assertThrows(ClientException.class,()->search.search("space",new float[]{1,2},1));
        assertThrows(ClientException.class,()->search.search("space",new float[]{Float.NaN,2,3},1));
        assertThrows(ClientException.class,()->search.search("space",new float[]{Float.POSITIVE_INFINITY,2,3},1));
        assertThrows(ClientException.class,()->search.search("space",new float[]{0,0,0},1));
        assertThrows(ClientException.class,()->search.search("space",new float[]{1,2,3},0));
        assertThrows(ClientException.class,()->search.search("space",new float[]{1,2,3},201));
    }

    /** 文档开关 SQL 失败时，保留原文档状态、分块选择及所有向量。 */
    @Test void failedDocumentToggleRollsBackWithoutTouchingIndexes() {
        String id=create("a");
        jdbc.execute("ALTER TABLE t_knowledge_document ADD CONSTRAINT reject_disable CHECK (enabled=1)");
        try {
            assertThrows(RuntimeException.class,()->documentAvailability.setEnabled("doc",false));
            assertEquals(1,jdbc.queryForObject("SELECT enabled FROM t_knowledge_document WHERE id='doc'",Integer.class));
            assertEquals(1,enabled(id));assertEquals(1,count("t_knowledge_vector"));
        } finally { jdbc.execute("ALTER TABLE t_knowledge_document DROP CONSTRAINT reject_disable"); }
    }


    /** 重新分块的模型调用期间，旧结果仍然可检索；只有最终事务提交后才发布新结果。 */
    @Test void rebuildPreparesOutsideTransactionAndPublishesCompleteIndex() {
        String old = create("old");
        prepareRebuild();
        answer = texts -> {
            assertEquals("old", content("t_knowledge_chunk", old));
            assertEquals(1, count("t_knowledge_vector"));
            assertEquals(old, search.search("space", new float[]{1, 1, 0.5f}, 10).get(0).chunkId());
            return texts.stream().map(text -> List.of(1f, (float) text.length(), 0.5f)).toList();
        };
        runRebuild();
        assertEquals(List.of("good", "bad"), jdbc.queryForList(
                "SELECT content FROM t_knowledge_chunk WHERE deleted=0 ORDER BY chunk_index", String.class));
        assertEquals(2, count("t_knowledge_vector"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM t_knowledge_vector WHERE id=?", Integer.class, old));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk c JOIN t_knowledge_vector v "
                + "ON c.id=v.id AND c.content=v.content WHERE c.deleted=0", Integer.class));
        assertEquals(2, docCount());
        assertEquals("success", jdbc.queryForObject("SELECT status FROM t_knowledge_document WHERE id='doc'", String.class));
        assertEquals("success", jdbc.queryForObject("SELECT status FROM t_knowledge_document_chunk_log", String.class));
        assertEquals(2, jdbc.queryForObject("SELECT chunk_count FROM t_knowledge_document_chunk_log", Integer.class));
    }

    @Test void modelFailureKeepsPublishedIndex() {
        String old = create("old");
        prepareRebuild();
        answer = texts -> { throw new IllegalStateException("model offline"); };
        runRebuild();
        assertFailedRebuildPreservesOldIndex(old);
    }

    @Test void invalidModelDimensionsKeepPublishedIndex() {
        String old = create("old");
        prepareRebuild();
        answer = texts -> texts.stream().map(text -> List.of(1f, 2f)).toList();
        runRebuild();
        assertFailedRebuildPreservesOldIndex(old);
    }

    @Test void parserFailureKeepsPublishedIndex() {
        String old = create("old");
        prepareRebuild();
        parsedText = null;
        runRebuild();
        assertFailedRebuildPreservesOldIndex(old);
    }

    @Test void emptyRebuildKeepsPublishedIndex() {
        String old = create("old");
        prepareRebuild();
        parsedText = "  \n  ";
        runRebuild();
        assertFailedRebuildPreservesOldIndex(old);
    }

    /** 真正让 SQL 在第 2 个新块、批量向量、计数/状态、成功日志处失败，验证此前全部写入回滚。 */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "t_knowledge_chunk", "t_knowledge_vector", "t_knowledge_document", "t_knowledge_document_chunk_log"})
    void rebuildDatabaseFailureRollsBackWholePublication(String table) {
        String old = create("old");
        prepareRebuild();
        var event = acceptedTask();
        String expression = table.equals("t_knowledge_chunk") || table.equals("t_knowledge_vector")
                ? "content <> 'bad'" : "status <> 'success'";
        jdbc.execute("ALTER TABLE " + table + " ADD CONSTRAINT reject_rebuild CHECK (" + expression + ")");
        try {
            documents.executeChunk(event);
            assertFailedRebuildPreservesOldIndex(old);
        } finally {
            jdbc.execute("ALTER TABLE " + table + " DROP CONSTRAINT reject_rebuild");
        }
    }

    @Test void rebuildDeleteFailureAlsoKeepsOldIndex() {
        String old = create("reject-delete");
        prepareRebuild();
        runRebuild();
        assertFailedRebuildPreservesOldIndex(old);
    }

    @Test void outerTransactionDoesNotIncludeModelOrPublication() {
        create("old");
        prepareRebuild();
        var event = acceptedTask();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            documents.executeChunk(event);
            status.setRollbackOnly();
        });
        assertEquals(2, docCount());
        assertEquals("success", jdbc.queryForObject("SELECT status FROM t_knowledge_document WHERE id='doc'", String.class));
        assertEquals(2, count("t_knowledge_vector"));
    }

    private com.documind.kb.mq.event.KnowledgeDocumentChunkEvent acceptedTask() {
        var event = tasks.prepare("doc", "tester");
        tasks.accept(event);
        return event;
    }

    private boolean runRebuild() { return documents.executeChunk(acceptedTask()); }

    private void prepareRebuild() {
        parsedText = "goodbad";
        jdbc.update("UPDATE t_knowledge_document SET status='success',chunk_strategy='fixed_size', "
                + "chunk_config='{\"chunkSize\":4,\"overlapSize\":0}'::jsonb WHERE id='doc'");
    }

    private void assertFailedRebuildPreservesOldIndex(String old) {
        assertEquals(1, count("t_knowledge_chunk"), "不能留下部分新块，也不能提交旧块的逻辑删除");
        assertEquals(0, jdbc.queryForObject("SELECT deleted FROM t_knowledge_chunk WHERE id=?", Integer.class, old));
        assertEquals(1, count("t_knowledge_vector"));
        assertEquals(content("t_knowledge_chunk", old), content("t_knowledge_vector", old));
        assertEquals(old, search.search("space", new float[]{1, 1, 0.5f}, 10).get(0).chunkId());
        assertEquals(1, docCount());
        assertEquals("failed", jdbc.queryForObject("SELECT status FROM t_knowledge_document WHERE id='doc'", String.class));
        assertEquals("failed", jdbc.queryForObject("SELECT status FROM t_knowledge_document_chunk_log", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT chunk_count FROM t_knowledge_document_chunk_log", Integer.class));
    }


    @Test void completedTaskIsNeverExecutedTwice() {
        create("old"); prepareRebuild();
        var event = acceptedTask();
        assertTrue(documents.executeChunk(event));
        int requests = modelRequests.size();
        assertFalse(documents.executeChunk(event));
        assertEquals(requests, modelRequests.size());
        assertEquals(1, count("t_knowledge_document_chunk_log"));
        assertEquals(2, count("t_knowledge_vector"));
    }

    @Test void failedTaskIsTerminalEvenIfModelRecovers() {
        String old = create("old"); prepareRebuild();
        var event = acceptedTask();
        answer = texts -> { throw new IllegalStateException("offline"); };
        assertFalse(documents.executeChunk(event));
        int requests = modelRequests.size();
        answer = this::embeddings;
        assertFalse(documents.executeChunk(event));
        assertEquals(requests, modelRequests.size());
        assertFailedRebuildPreservesOldIndex(old);
        // 用户重新点击创建另一任务；失败任务本身不会重跑。
        var next = acceptedTask();
        assertNotEquals(event.getTaskId(), next.getTaskId());
        assertTrue(next.getTaskVersion() > event.getTaskVersion());
        assertTrue(documents.executeChunk(next));
    }

    @Test void twoConsumersCanOnlyClaimOneExecution() throws Exception {
        create("old"); prepareRebuild();
        var event = acceptedTask();
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        answer = texts -> { entered.countDown(); await(release); return embeddings(texts); };
        var pool = Executors.newSingleThreadExecutor();
        try {
            var first = pool.submit(() -> documents.executeChunk(event));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertFalse(documents.executeChunk(event));
            release.countDown();
            assertTrue(first.get(10, TimeUnit.SECONDS));
            assertEquals(2, modelRequests.size(), "一次旧数据建模 + 一次任务建模");
        } finally { release.countDown(); pool.shutdownNow(); }
    }

    @Test void twoSubmittersCannotCreateTwoActiveTasks() throws Exception {
        var a = tasks.prepare("doc", "tester"); var b = tasks.prepare("doc", "tester");
        var barrier = new CyclicBarrier(2); var pool = Executors.newFixedThreadPool(2);
        try {
            java.util.function.Function<com.documind.kb.mq.event.KnowledgeDocumentChunkEvent, Callable<Boolean>> submit = event -> () -> {
                barrier.await(10, TimeUnit.SECONDS);
                try { tasks.accept(event); return true; } catch (ClientException e) { return false; }
            };
            var first = pool.submit(submit.apply(a)); var second = pool.submit(submit.apply(b));
            assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertEquals(1, count("t_knowledge_document_chunk_log"));
            assertEquals(1L, jdbc.queryForObject("SELECT chunk_version FROM t_knowledge_document WHERE id='doc'", Long.class));
        } finally { pool.shutdownNow(); }
    }

    @Test void taskAndRunningFlagRollbackTogetherOnSubmissionFailure() {
        var event = tasks.prepare("doc", "tester");
        assertThrows(IllegalStateException.class, () -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            tasks.accept(event);
            throw new IllegalStateException("local transaction failed");
        }));
        assertEquals(0, count("t_knowledge_document_chunk_log"));
        assertEquals("success", jdbc.queryForObject("SELECT status FROM t_knowledge_document WHERE id='doc'", String.class));
        assertEquals(0L, jdbc.queryForObject("SELECT chunk_version FROM t_knowledge_document WHERE id='doc'", Long.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void queuedOrClaimedProcessExitBecomesFailedWithoutReexecution(boolean claimed) {
        String old = create("old"); prepareRebuild();
        var event = acceptedTask();
        if (claimed) assertNotNull(tasks.claim(event));
        expire(event.getTaskId());
        assertEquals(1, tasks.recoverExpired());
        int requests = modelRequests.size();
        assertFalse(documents.executeChunk(event));
        assertEquals(requests, modelRequests.size());
        assertFailedRebuildPreservesOldIndex(old);
    }

    @Test void expiredTaskCannotPublishEvenBeforeWatchdogRuns() {
        String old = create("old"); prepareRebuild();
        var event = acceptedTask();
        answer = texts -> { expire(event.getTaskId()); return embeddings(texts); };
        assertFalse(documents.executeChunk(event));
        assertFailedRebuildPreservesOldIndex(old);
    }

    @Test void lateOldTaskCannotOverwriteNewTaskOrItsStatus() throws Exception {
        create("old"); prepareRebuild();
        var oldTask = acceptedTask();
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        answer = texts -> { entered.countDown(); await(release); return embeddings(texts); };
        var pool = Executors.newSingleThreadExecutor();
        try {
            var oldExecution = pool.submit(() -> documents.executeChunk(oldTask));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            expire(oldTask.getTaskId()); assertEquals(1, tasks.recoverExpired());
            parsedText = "NEW!"; answer = this::embeddings;
            var next = acceptedTask();
            assertTrue(documents.executeChunk(next));
            release.countDown(); assertFalse(oldExecution.get(10, TimeUnit.SECONDS));
            tasks.fail(oldTask, "late error");
            assertEquals(List.of("NEW!"), jdbc.queryForList("SELECT content FROM t_knowledge_chunk WHERE deleted=0", String.class));
            assertEquals(List.of("NEW!"), jdbc.queryForList("SELECT content FROM t_knowledge_vector", String.class));
            assertEquals("success", jdbc.queryForObject("SELECT status FROM t_knowledge_document WHERE id='doc'", String.class));
            assertEquals("success", jdbc.queryForObject("SELECT status FROM t_knowledge_document_chunk_log WHERE id=?", String.class, next.getTaskId()));
            assertEquals(next.getTaskVersion(), jdbc.queryForObject("SELECT chunk_version FROM t_knowledge_document WHERE id='doc'", Long.class));
        } finally { release.countDown(); pool.shutdownNow(); }
    }

    @Test void deletingDocumentWhileModelRunsCannotCreateOrphanChunks() {
        create("old"); prepareRebuild();
        var event = acceptedTask();
        answer = texts -> { documents.delete("doc"); return embeddings(texts); };
        assertFalse(documents.executeChunk(event));
        assertEquals(0, count("t_knowledge_vector"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk WHERE deleted=0", Integer.class));
        assertEquals("failed", jdbc.queryForObject("SELECT status FROM t_knowledge_document_chunk_log WHERE id=?", String.class, event.getTaskId()));
        assertFalse(documents.executeChunk(event));
    }

    @Test void activeTaskBlocksManualMaintenanceAndConfigurationChanges() {
        String old = create("old"); var event = acceptedTask();
        assertThrows(ClientException.class, () -> service.update("doc", old, edit("edited")));
        assertThrows(ClientException.class, () -> service.create("doc", createRequest("extra")));
        assertThrows(ClientException.class, () -> service.delete("doc", old));
        assertThrows(ClientException.class, () -> service.enableChunk("doc", old, false));
        assertThrows(ClientException.class, () -> documentAvailability.setEnabled("doc", false));
        var request = new KnowledgeDocumentUpdateRequest(); request.setDocName("changed");
        assertThrows(ClientException.class, () -> documents.update("doc", request));
        tasks.fail(event, "cancelled for test");
        assertEquals("old", content("t_knowledge_chunk", old));
        assertEquals(1, count("t_knowledge_vector"));
    }

    @Test void changedConfigurationInvalidatesPreparedSubmission() {
        var event = tasks.prepare("doc", "tester");
        var request = new KnowledgeDocumentUpdateRequest(); request.setDocName("new-name");
        documents.update("doc", request);
        assertThrows(ClientException.class, () -> tasks.accept(event));
        assertEquals(0, count("t_knowledge_document_chunk_log"));
    }

    @Test void brokerChecksTheExactCommittedTaskRegardlessOfLaterState() {
        var checker = new com.documind.kb.mq.KnowledgeDocumentChunkTransactionChecker(
                getTaskMapper(), null);
        var event = tasks.prepare("doc", "tester");
        assertFalse(checker.check(event));
        tasks.accept(event); assertTrue(checker.check(event));
        tasks.fail(event, "failed"); assertTrue(checker.check(event));
        var newer = acceptedTask(); assertTrue(documents.executeChunk(newer));
        assertTrue(checker.check(event)); assertTrue(checker.check(newer));
        var wrong = new com.documind.kb.mq.event.KnowledgeDocumentChunkEvent(event.getDocId(),event.getTaskId(),
                event.getTaskVersion()+1,event.getKbId(),event.getOperator());
        assertFalse(checker.check(wrong));
        documents.delete("doc"); assertTrue(checker.check(event));
    }

    @Test void legacyMessagesWithoutTaskIdentityAreAcknowledgedWithoutExecution() {
        var legacy = com.documind.kb.mq.event.KnowledgeDocumentChunkEvent.builder().docId("doc").kbId("kb").build();
        assertFalse(documents.executeChunk(legacy));
        assertEquals(0, count("t_knowledge_document_chunk_log")); assertTrue(modelRequests.isEmpty());
    }

    @Test void scheduledCandidateOnlyReplacesFileWhenItsLeaseAndTaskAreCurrent() {
        create("old"); prepareRebuild();
        insertSchedule();
        var event = tasks.prepare("doc", "system");
        event.setTaskId("schedule-exec");
        tasks.accept(event, new com.documind.kb.schedule.ScheduleLockLease("schedule", "owner"));
        var stored = com.documind.repository.storage.dto.StoredFileDTO.builder()
                .url("test://new").originalFilename("new.txt").detectedType("txt").size(7L).build();
        assertTrue(documents.executeRefresh(event, stored));
        assertEquals("success", jdbc.queryForObject("SELECT status FROM t_knowledge_document_schedule_exec WHERE id='schedule-exec'", String.class));
        assertEquals("test://new", jdbc.queryForObject("SELECT file_url FROM t_knowledge_document WHERE id='doc'", String.class));
        assertEquals(2, count("t_knowledge_vector"));
    }

    @Test void lostScheduleLeasePreventsPublishingCandidateFileAndIndex() {
        String old = create("old"); prepareRebuild(); insertSchedule();
        var event = tasks.prepare("doc", "system");
        event.setTaskId("schedule-exec");
        tasks.accept(event, new com.documind.kb.schedule.ScheduleLockLease("schedule", "owner"));
        answer = texts -> {
            jdbc.update("UPDATE t_knowledge_document_schedule SET lock_owner='new-owner' WHERE id='schedule'");
            return embeddings(texts);
        };
        var stored = com.documind.repository.storage.dto.StoredFileDTO.builder()
                .url("test://new").originalFilename("new.txt").detectedType("txt").size(7L).build();
        assertFalse(documents.executeRefresh(event, stored));
        assertEquals("failed", jdbc.queryForObject("SELECT status FROM t_knowledge_document_schedule_exec WHERE id='schedule-exec'", String.class));
        assertEquals("test://manual", jdbc.queryForObject("SELECT file_url FROM t_knowledge_document WHERE id='doc'", String.class));
        assertFailedRebuildPreservesOldIndex(old);
    }

    private KnowledgeDocumentChunkLogMapper taskMapper;
    private KnowledgeDocumentChunkLogMapper getTaskMapper() { return taskMapper; }
    private void insertSchedule() {
        jdbc.update("INSERT INTO t_knowledge_document_schedule(id,doc_id,kb_id,cron_expr,enabled,lock_owner,lock_until) "
                + "VALUES ('schedule','doc','kb','0 */5 * * * *',1,'owner',now()+interval '10 minutes')");
        jdbc.update("INSERT INTO t_knowledge_document_schedule_exec(id,schedule_id,doc_id,kb_id,status,start_time,lock_token,deadline,old_file_url,candidate_url,file_name) "
                + "VALUES ('schedule-exec','schedule','doc','kb','running',now(),'owner',now()+interval '30 minutes','test://manual','test://new','new.txt')");
        jdbc.update("INSERT INTO t_knowledge_file_cleanup(id,doc_id,file_url,exec_id,state,next_attempt_time) VALUES ('candidate','doc','test://new','schedule-exec','staged',now())");
    }
    private List<List<Float>> embeddings(List<String> texts) {
        return texts.stream().map(text -> List.of(1f, (float) text.length(), 0.5f)).toList();
    }
    private void expire(String taskId) {
        jdbc.update("UPDATE t_knowledge_document_chunk_log SET deadline=now()-interval '1 minute' WHERE id=?", taskId);
    }
    private static void await(CountDownLatch latch) {
        try { if (!latch.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("test barrier timed out"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
    }

    @Test void scheduledProcessExitAlsoClosesItsExecutionLog() {
        create("old"); insertSchedule();
        var event = tasks.prepare("doc", "system"); event.setTaskId("schedule-exec");
        tasks.accept(event, new com.documind.kb.schedule.ScheduleLockLease("schedule", "owner"));
        assertNotNull(tasks.claim(event)); expire(event.getTaskId());
        assertEquals(1, tasks.recoverExpired());
        assertEquals("failed", jdbc.queryForObject("SELECT status FROM t_knowledge_document_schedule_exec WHERE id='schedule-exec'", String.class));
        assertFalse(documents.executeChunk(event));
    }

    @Test void expiredScheduleLeaseCannotBeRevivedByLateHeartbeat() {
        insertSchedule();
        jdbc.update("UPDATE t_knowledge_document_schedule SET lock_until=now()-interval '1 minute'");
        var manager = new com.documind.kb.schedule.ScheduleLockManager(
                scheduleMapper, new com.documind.kb.config.KnowledgeScheduleProperties());
        try {
            assertFalse(manager.renew(new com.documind.kb.schedule.ScheduleLockLease("schedule", "owner")));
        } finally { manager.shutdown(); }
    }

    @Test void migrationUpgradesLegacyTasksAndCanRunTwice() throws Exception {
        jdbc.update("UPDATE t_knowledge_document SET status='running' WHERE id='doc'");
        jdbc.update("INSERT INTO t_knowledge_document_chunk_log(id,doc_id,status) VALUES ('legacy','doc','running')");
        jdbc.update("INSERT INTO t_knowledge_document_schedule_exec(id,schedule_id,doc_id,kb_id,status) "
                + "VALUES ('legacy-exec','schedule','doc','kb','running')");
        jdbc.execute("ALTER TABLE t_knowledge_document DROP COLUMN chunk_task_id, DROP COLUMN chunk_version");
        jdbc.execute("ALTER TABLE t_knowledge_document_chunk_log DROP COLUMN task_version, DROP COLUMN deadline, "
                + "DROP COLUMN schedule_id, DROP COLUMN schedule_token");
        var migration = java.nio.file.Path.of(System.getProperty("basedir"), "../../docs/database/migrations/20261028_kb_task_versions.sql");
        String sql = java.nio.file.Files.readString(migration);
        jdbc.execute(sql); jdbc.execute(sql);
        assertEquals("failed", jdbc.queryForObject("SELECT status FROM t_knowledge_document WHERE id='doc'", String.class));
        assertEquals("failed", jdbc.queryForObject("SELECT status FROM t_knowledge_document_chunk_log WHERE id='legacy'", String.class));
        assertEquals(0L, jdbc.queryForObject("SELECT chunk_version FROM t_knowledge_document WHERE id='doc'", Long.class));
        assertEquals("failed", jdbc.queryForObject("SELECT status FROM t_knowledge_document_schedule_exec WHERE id='legacy-exec'", String.class));
        var next = acceptedTask(); assertTrue(documents.executeChunk(next));
    }

    private KnowledgeDocumentScheduleMapper scheduleMapper;

    @Test void deadlineIsCheckedAgainAfterDatabaseWritesBeforeCommit() {
        String old = create("old"); prepareRebuild(); var event = acceptedTask();
        jdbc.execute("CREATE FUNCTION " + schema + ".expire_during_publish() RETURNS trigger AS $$ BEGIN "
                + "UPDATE t_knowledge_document_chunk_log SET deadline=now()-interval '1 minute' "
                + "WHERE id=(SELECT chunk_task_id FROM t_knowledge_document WHERE id='doc'); RETURN NEW; END; $$ LANGUAGE plpgsql");
        jdbc.execute("CREATE TRIGGER expire_publish AFTER INSERT ON t_knowledge_chunk "
                + "FOR EACH ROW EXECUTE FUNCTION " + schema + ".expire_during_publish()");
        try {
            assertFalse(documents.executeChunk(event));
            assertFailedRebuildPreservesOldIndex(old);
        } finally {
            jdbc.execute("DROP TRIGGER expire_publish ON t_knowledge_chunk");
            jdbc.execute("DROP FUNCTION " + schema + ".expire_during_publish()");
        }
    }

    @Test void transactionMessageCommitsLocalTaskBeforeReturningCommitEvenWithOuterTransaction() {
        var event = tasks.prepare("doc", "tester");
        var listener = new com.documind.foundation.mq.producer.DelegatingTransactionListener();
        org.springframework.test.util.ReflectionTestUtils.setField(listener, "transactionManager", transactionManager);
        listener.registerLocalTransaction("tx", ignored -> tasks.accept(event));
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            var state = listener.executeLocalTransaction(org.springframework.messaging.support.MessageBuilder
                    .withPayload("message").setHeader("TRANSACTION_CONTEXT_ID", "tx").build(), null);
            assertEquals(org.apache.rocketmq.spring.core.RocketMQLocalTransactionState.COMMIT, state);
            status.setRollbackOnly();
        });
        assertEquals(1, count("t_knowledge_document_chunk_log"));
        assertTrue(documents.executeChunk(event));
    }

    @Test void longModelErrorCannotBreakFailureRecordingInScheduleSummary() {
        insertSchedule();
        var event = tasks.prepare("doc", "system"); event.setTaskId("schedule-exec");
        var lease = new com.documind.kb.schedule.ScheduleLockLease("schedule", "owner");
        tasks.accept(event, lease);
        String error = "model error ".repeat(100);
        tasks.fail(event, error);
        var manager = refreshStates;
        var ctx = com.documind.kb.schedule.ScheduleStateContext.builder().execId("schedule-exec").docId("doc")
                .startTime(new Date()).nextRunTime(new Date(System.currentTimeMillis()+300_000)).build();
        assertTrue(manager.markFailedIfOwned(lease, ctx, error));
        assertEquals(error, jdbc.queryForObject("SELECT error_message FROM t_knowledge_document_chunk_log", String.class));
        assertEquals(512, jdbc.queryForObject("SELECT length(last_error) FROM t_knowledge_document_schedule", Integer.class));
        assertEquals("failed", jdbc.queryForObject("SELECT status FROM t_knowledge_document_schedule_exec", String.class));
    }

    private KnowledgeDocumentScheduleExecMapper scheduleExecMapper;

    private com.documind.repository.embedding.config.AiModelProperties.ModelCandidate candidate(String id) {
        var candidate = new com.documind.repository.embedding.config.AiModelProperties.ModelCandidate();
        candidate.setId(id); candidate.setModel(id + "-native"); candidate.setProvider("test");
        candidate.setUrl("http://model.test"); candidate.setDimension(3);
        return candidate;
    }

    private String createBase(String name, String collection, String model) {
        var request = new KnowledgeBaseCreateDTO(); request.setName(name); request.setCollectionName(collection); request.setEmbeddingModel(model);
        return bases.create(request);
    }
    private KnowledgeBaseUpdateDTO baseChange(String name, String model) {
        var request = new KnowledgeBaseUpdateDTO(); request.setName(name); request.setEmbeddingModel(model); return request;
    }

    @Test void knowledgeBaseNamesAreNormalizedAndUnique() {
        String id = createBase("  项目  A  ", "project_a", "test-model-native");
        assertEquals("项目 A", bases.queryById(id).getName());
        assertEquals("test-model", bases.queryById(id).getEmbeddingModel());
        assertThrows(ClientException.class, () -> createBase("项目   A", "project_b", "test-model"));
        bases.rename(id, baseChange("  新  名称  ", null));
        assertEquals("新 名称", bases.queryById(id).getName());
        assertThrows(org.springframework.dao.DuplicateKeyException.class, () -> jdbc.update(
                "INSERT INTO t_knowledge_base(id,name,embedding_model,collection_name,created_by) VALUES ('dup',' 新  名称 ','test-model','dup','tester')"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"", "UPPER", "_prefix", "bad-path", "../outside", "with space"})
    void invalidCollectionsAreRejectedBeforeInsertion(String collection) {
        assertThrows(ClientException.class, () -> createBase("new", collection, "test-model"));
        assertEquals(1, count("t_knowledge_base"));
    }

    @Test void invalidNamesOrExplicitModelsAreNotSaved() {
        assertThrows(ClientException.class, () -> createBase(null, "new", "test-model"));
        assertThrows(ClientException.class, () -> createBase("   ", "new", "test-model"));
        assertThrows(ClientException.class, () -> createBase("x".repeat(129), "new", "test-model"));
        assertThrows(ClientException.class, () -> createBase("valid", "new", "missing"));
        assertThrows(ClientException.class, () -> createBase("valid", "new", null));
        assertEquals(1, count("t_knowledge_base"));
    }

    @Test void deletedNamesCanBeReusedButCollectionsRemainReserved() {
        String id = createBase("temporary", "reserved", "test-model"); bases.delete(id);
        assertThrows(ClientException.class, () -> createBase("different", "reserved", "test-model"));
        String next = createBase("temporary", "new_space", "test-model");
        assertNotEquals(id, next);
    }

    @Test void concurrentKnowledgeBaseCreatesCannotCommitDuplicateNames() throws Exception {
        var pool = Executors.newFixedThreadPool(2); var barrier = new CyclicBarrier(2);
        try {
            java.util.function.Function<String, Callable<Boolean>> action = collection -> () -> {
                UserContext.set(LoginUser.builder().username("tester").build());
                try {
                    barrier.await(10, TimeUnit.SECONDS);
                    try { createBase("parallel", collection, "test-model"); return true; } catch (ClientException e) { return false; }
                } finally { UserContext.clear(); }
            };
            var first = pool.submit(action.apply("first")); var second = pool.submit(action.apply("second"));
            assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM t_knowledge_base WHERE name='parallel' AND deleted=0", Integer.class));
        } finally { pool.shutdownNow(); }
    }

    @Test void concurrentRenamesCannotCommitDuplicateNames() throws Exception {
        String a = createBase("left", "left", "test-model"), b = createBase("right", "right", "test-model");
        var pool = Executors.newFixedThreadPool(2); var barrier = new CyclicBarrier(2);
        try {
            java.util.function.Function<String, Callable<Boolean>> action = id -> () -> {
                barrier.await(10, TimeUnit.SECONDS);
                try { bases.rename(id, baseChange("same", null)); return true; } catch (ClientException e) { return false; }
            };
            var first = pool.submit(action.apply(a)); var second = pool.submit(action.apply(b));
            assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM t_knowledge_base WHERE name='same' AND deleted=0", Integer.class));
        } finally { pool.shutdownNow(); }
    }

    @Test void modelCanChangeBeforeIndexingButNotAfterChunksExist() {
        bases.rename("kb", baseChange(null, "other-model"));
        assertEquals("other-model", bases.queryById("kb").getEmbeddingModel());
        bases.rename("kb", baseChange(null, "test-model"));
        create("indexed");
        assertThrows(ClientException.class, () -> bases.rename("kb", baseChange(null, "other-model")));
        assertEquals("test-model", bases.queryById("kb").getEmbeddingModel());
    }

    @Test void runningTasksAndResidualVectorsAlsoPreventModelSwitch() {
        var event = acceptedTask();
        assertThrows(ClientException.class, () -> bases.rename("kb", baseChange(null, "other-model")));
        tasks.fail(event, "finish for test");
        jdbc.update("INSERT INTO t_knowledge_vector VALUES ('orphan','space','orphan','{}','[1,2,3]')");
        assertThrows(ClientException.class, () -> bases.rename("kb", baseChange(null, "other-model")));
    }

    @Test void oldManualEmbeddingCannotWriteAfterModelSwitch() {
        answer = texts -> {
            bases.rename("kb", baseChange(null, "other-model")); return embeddings(texts);
        };
        assertThrows(ClientException.class, () -> create("old-model-text"));
        assertEquals(0, count("t_knowledge_chunk")); assertEquals(0, count("t_knowledge_vector"));
    }

    private void urlDocument(int enabled, String cron) {
        jdbc.update("UPDATE t_knowledge_document SET source_type='url', source_location='https://a.test/doc', schedule_enabled=?,schedule_cron=? WHERE id='doc'", enabled, cron);
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> schedules.sync(null, documentMapper.selectById("doc")));
    }
    private KnowledgeDocumentUpdateRequest scheduleChange(Integer enabled, String cron) {
        var request = new KnowledgeDocumentUpdateRequest(); request.setScheduleEnabled(enabled); request.setScheduleCron(cron); return request;
    }
    private void addRemoteBaseline() {
        jdbc.update("UPDATE t_knowledge_document_schedule SET last_etag='etag-a',last_modified='old-time',last_content_hash='hash-a',lock_owner='old-lease',lock_until=now()+interval '10 minutes' WHERE doc_id='doc'");
    }
    private String scheduleString(String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM t_knowledge_document_schedule WHERE doc_id='doc'", String.class);
    }

    @Test void enablingSyncAfterUploadCreatesScheduleAndClosingItStopsScanning() {
        urlDocument(0, null);
        assertEquals(0, count("t_knowledge_document_schedule"));
        documents.update("doc", scheduleChange(1, "0 */5 * * * *"));
        assertEquals(1, count("t_knowledge_document_schedule"));
        assertEquals("1", scheduleString("enabled")); assertNotNull(scheduleString("next_run_time"));
        documents.update("doc", scheduleChange(0, ""));
        assertEquals("0", scheduleString("enabled")); assertNull(scheduleString("next_run_time"));
        assertNull(scheduleString("cron_expr"));
        assertNull(documents.get("doc").getScheduleCron());
    }

    @Test void disabledDocumentKeepsConfiguredSyncAndReenableRecalculatesNextRun() {
        create("old"); urlDocument(1, "0 */5 * * * *"); addRemoteBaseline();
        documentAvailability.setEnabled("doc", false);
        assertEquals("0", scheduleString("enabled")); assertNull(scheduleString("next_run_time"));
        assertNull(scheduleString("lock_owner")); assertEquals("etag-a", scheduleString("last_etag"));
        documentAvailability.setEnabled("doc", true);
        assertEquals("1", scheduleString("enabled")); assertNotNull(scheduleString("next_run_time"));
        assertEquals(1, count("t_knowledge_vector"));
    }

    @Test void cronChangeUpdatesNextRunImmediatelyAndKeepsContentBaseline() {
        urlDocument(1, "0 */5 * * * *"); addRemoteBaseline();
        jdbc.update("UPDATE t_knowledge_document_schedule SET next_run_time='2099-01-01'");
        documents.update("doc", scheduleChange(null, "0 */2 * * * *"));
        assertEquals("0 */2 * * * *", scheduleString("cron_expr"));
        Date next = jdbc.queryForObject("SELECT next_run_time FROM t_knowledge_document_schedule", Date.class);
        assertTrue(next.after(new Date())); assertTrue(next.before(new Date(System.currentTimeMillis()+180_000)));
        assertEquals("etag-a", scheduleString("last_etag")); assertNull(scheduleString("lock_owner"));
    }

    @Test void urlChangeClearsBaselineAndInvalidatesOldFetcherLease() {
        urlDocument(1, "0 */5 * * * *"); addRemoteBaseline();
        String scheduleId = scheduleString("id");
        var request = new KnowledgeDocumentUpdateRequest(); request.setSourceLocation(" https://b.test/doc ");
        documents.update("doc", request);
        assertEquals("https://b.test/doc", documents.get("doc").getSourceLocation());
        assertNull(scheduleString("last_etag")); assertNull(scheduleString("last_modified"));
        assertNull(scheduleString("last_content_hash")); assertNull(scheduleString("lock_owner"));
        var ctx = com.documind.kb.schedule.ScheduleStateContext.builder().docId("doc").startTime(new Date()).build();
        var state = refreshStates;
        assertFalse(state.markSkippedIfOwned(new com.documind.kb.schedule.ScheduleLockLease(scheduleId,"old-lease"), ctx,
                com.documind.repository.storage.fetcher.RemoteFileFetcher.RemoteFetchResult.skipped("304", "etag-a", "old-time", "hash-a")));
        assertNull(scheduleString("last_etag"));
    }

    @Test void omittedScheduleFieldsPreserveConfigurationAndDueTime() {
        urlDocument(1, "0 */5 * * * *"); addRemoteBaseline();
        String next = scheduleString("next_run_time");
        var request = new KnowledgeDocumentUpdateRequest(); request.setDocName("renamed");
        documents.update("doc", request);
        assertEquals(next, scheduleString("next_run_time")); assertEquals("etag-a", scheduleString("last_etag"));
        assertEquals("0 */5 * * * *", documents.get("doc").getScheduleCron());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"bad", "* * * * * *", ""})
    void invalidOrTooFrequentCronDoesNotChangeDocument(String cron) {
        urlDocument(1, "0 */5 * * * *");
        assertThrows(ClientException.class, () -> documents.update("doc", scheduleChange(1, cron)));
        assertEquals("0 */5 * * * *", documents.get("doc").getScheduleCron());
        assertEquals(0L, documentMapper.selectById("doc").getChunkVersion());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"", "ftp://example.test/a", "/relative", "not-a-url"})
    void invalidUrlCannotBeSaved(String url) {
        urlDocument(0, null);
        var request = new KnowledgeDocumentUpdateRequest(); request.setSourceLocation(url);
        assertThrows(ClientException.class, () -> documents.update("doc", request));
        assertEquals("https://a.test/doc", documents.get("doc").getSourceLocation());
    }

    @Test void localFilesCannotEnableRemoteSync() {
        assertThrows(ClientException.class, () -> documents.update("doc", scheduleChange(1, "0 */5 * * * *")));
        assertEquals(0, count("t_knowledge_document_schedule"));
    }

    @Test void scheduleInsertFailureRollsBackDocumentSettingsAndVersion() {
        urlDocument(0, null);
        jdbc.execute("ALTER TABLE t_knowledge_document_schedule ADD CONSTRAINT reject_sync CHECK(enabled=0)");
        try {
            assertThrows(RuntimeException.class, () -> documents.update("doc", scheduleChange(1,"0 */5 * * * *")));
            assertEquals(0, documents.get("doc").getScheduleEnabled());
            assertEquals(0L, documentMapper.selectById("doc").getChunkVersion());
            assertEquals(0, count("t_knowledge_document_schedule"));
        } finally { jdbc.execute("ALTER TABLE t_knowledge_document_schedule DROP CONSTRAINT reject_sync"); }
    }

    @Test void scheduleDisableFailureRollsBackDocumentToggle() {
        create("old"); urlDocument(1, "0 */5 * * * *");
        jdbc.execute("ALTER TABLE t_knowledge_document_schedule ADD CONSTRAINT reject_disable_schedule CHECK(enabled=1)");
        try {
            assertThrows(RuntimeException.class, () -> documentAvailability.setEnabled("doc",false));
            assertEquals(1, jdbc.queryForObject("SELECT enabled FROM t_knowledge_document WHERE id='doc'",Integer.class));
            assertEquals("1", scheduleString("enabled")); assertEquals(1, count("t_knowledge_vector"));
        } finally { jdbc.execute("ALTER TABLE t_knowledge_document_schedule DROP CONSTRAINT reject_disable_schedule"); }
    }

    @Test void sourceValidationIsSharedWithUploadAndValidUrlUploadCreatesSchedule() {
        var request = new KnowledgeDocumentUploadDTO(); request.setSourceType("url");
        request.setSourceLocation("https://a.test/doc"); request.setScheduleEnabled(true); request.setScheduleCron("* * * * * *");
        assertThrows(ClientException.class, () -> documents.upload("kb", request, null));
        assertEquals(1, count("t_knowledge_document"));
        request.setScheduleCron("0 */5 * * * *");
        var stored = com.documind.repository.storage.dto.StoredFileDTO.builder().url("space/new.txt")
                .originalFilename("new.txt").detectedType("txt").size(10L).build();
        org.mockito.Mockito.when(remote.fetchAndStore("space","https://a.test/doc")).thenReturn(stored);
        var uploaded = documents.upload("kb", request, null);
        assertEquals(1, jdbc.queryForObject("SELECT enabled FROM t_knowledge_document_schedule WHERE doc_id=?", Integer.class, uploaded.getId()));
    }

    @Test void nameMigrationRefusesCollisionsAndCanBeRepeatedAfterResolution() throws Exception {
        jdbc.execute("DROP INDEX uk_kb_active_name");
        jdbc.update("INSERT INTO t_knowledge_base(id,name,embedding_model,collection_name,created_by) VALUES ('collision',' test ','test-model','collision','tester')");
        String sql = java.nio.file.Files.readString(java.nio.file.Path.of(System.getProperty("basedir"), "../../docs/database/migrations/20261028_kb_names.sql"));
        assertThrows(RuntimeException.class, () -> jdbc.execute(sql));
        assertEquals(" test ", jdbc.queryForObject("SELECT name FROM t_knowledge_base WHERE id='collision'", String.class));
        jdbc.update("UPDATE t_knowledge_base SET name=' other  name ' WHERE id='collision'");
        jdbc.execute(sql); jdbc.execute(sql);
        assertEquals("other name", jdbc.queryForObject("SELECT name FROM t_knowledge_base WHERE id='collision'", String.class));
    }

    @Test void scheduleUpdateFailureRollsBackCronAndVersion() {
        urlDocument(1, "0 */5 * * * *"); String next = scheduleString("next_run_time");
        jdbc.execute("ALTER TABLE t_knowledge_document_schedule ADD CONSTRAINT reject_cron CHECK(cron_expr <> '0 */2 * * * *')");
        try {
            assertThrows(RuntimeException.class, () -> documents.update("doc", scheduleChange(null, "0 */2 * * * *")));
            assertEquals("0 */5 * * * *", documents.get("doc").getScheduleCron());
            assertEquals("0 */5 * * * *", scheduleString("cron_expr"));
            assertEquals(next, scheduleString("next_run_time"));
            assertEquals(0L, documentMapper.selectById("doc").getChunkVersion());
        } finally { jdbc.execute("ALTER TABLE t_knowledge_document_schedule DROP CONSTRAINT reject_cron"); }
    }

    @Test void omittedCronAndExplicitEmptyCronHaveDifferentMeanings() {
        urlDocument(1, "0 */5 * * * *");
        documents.update("doc", scheduleChange(0, null));
        assertEquals("0 */5 * * * *", documents.get("doc").getScheduleCron());
        documents.update("doc", scheduleChange(null, ""));
        assertNull(documents.get("doc").getScheduleCron()); assertNull(scheduleString("cron_expr"));
    }

    @Test void uploadsRejectMissingOrInvalidSourceType() {
        var request = new KnowledgeDocumentUploadDTO(); request.setSourceType("ftp");
        assertThrows(ClientException.class, () -> documents.upload("kb", request, null));
        request.setSourceType(null);
        assertThrows(ClientException.class, () -> documents.upload("kb", request, null));
        assertEquals(1, count("t_knowledge_document"));
    }

    @Test void cronValidationDoesNotMissShortIntervalAfterFirstTrigger() {
        var at = java.time.LocalDateTime.of(2026,10,28,10,0,0,500_000_000);
        Date from = Date.from(at.atZone(java.time.ZoneId.systemDefault()).toInstant());
        assertTrue(com.documind.kb.schedule.CronScheduleHelper.isIntervalLessThan("0,1 0 * * * *", from, 60));
    }

    @Test void existingModelAliasCanBeCanonicalizedWithoutRebuildingVectors() {
        String chunk = create("indexed");
        jdbc.update("UPDATE t_knowledge_base SET embedding_model='test-model-native' WHERE id='kb'");
        String xmin = jdbc.queryForObject("SELECT xmin::text FROM t_knowledge_vector WHERE id=?", String.class, chunk);
        bases.rename("kb", baseChange(null, "test-model"));
        assertEquals("test-model", bases.queryById("kb").getEmbeddingModel());
        assertEquals(xmin, jdbc.queryForObject("SELECT xmin::text FROM t_knowledge_vector WHERE id=?", String.class, chunk));
    }

}
