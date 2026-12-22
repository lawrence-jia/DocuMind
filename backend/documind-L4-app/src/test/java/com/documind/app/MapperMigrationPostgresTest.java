package com.documind.app;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.documind.app.audit.service.AuditRetentionJob;
import com.documind.app.profile.AvatarAssetMapper;
import com.documind.app.profile.AvatarCleanupJob;
import com.documind.identity.dao.entity.UserDO;
import com.documind.identity.dao.mapper.UserMapper;
import com.documind.kb.config.KnowledgeScheduleProperties;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.kb.dao.mapper.KnowledgeDataSourceMapper;
import com.documind.kb.dao.mapper.KnowledgeDataSourceRunMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentScheduleMapper;
import com.documind.kb.dao.mapper.KnowledgeFileCleanupMapper;
import com.documind.kb.datasource.KnowledgeDataSourceService;
import com.documind.kb.schedule.KnowledgeFileCleanupService;
import com.documind.kb.service.impl.KnowledgeDocumentScheduleService;
import com.documind.rag.dao.mapper.RagHistoryMapper;
import com.documind.rag.history.RagHistoryStore;
import com.documind.rag.trace.RagTraceMapper;
import com.documind.rag.trace.RagTraceQueryService;
import com.documind.rag.trace.RagTraceRecorder;
import com.documind.repository.audit.dao.mapper.BizChangeLogMapper;
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.storage.config.RagStorageProperties;
import com.documind.repository.storage.spi.ObjectStorageClient;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.documind.kb.dao.mapper.RetrievalPatchMapper;
import com.documind.kb.ingestion.IndexStorageLedger;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.kb.service.RetrievalPatchService;
import com.documind.kb.service.RetrievalPatchService.*;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.EvidenceSnapshot;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.RagEvidence;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.retrieval.RetrievalDiagnostics;
import com.documind.rag.service.EvidenceGap;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.rerank.ConfiguredReranker;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@EnabledIfEnvironmentVariable(named = "DOCUMIND_TEST_JDBC_URL", matches = ".+")
class MapperMigrationPostgresTest {
    private final String schema = "mapper_" + UUID.randomUUID().toString().replace("-", "");
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager transactions;
    private DSLContext dsl;

    @BeforeEach
    void setup() throws Exception {
        String url = System.getenv("DOCUMIND_TEST_JDBC_URL");
        String user = System.getenv().getOrDefault("DOCUMIND_TEST_DB_USER", "postgres");
        String password = System.getenv().getOrDefault("DOCUMIND_TEST_DB_PASSWORD", "postgres");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        // V11 checks public for this index, and V18 drops the unqualified name.
        assertFalse(
                admin.queryForObject("SELECT to_regclass('public.idx_chunk_bm25') IS NOT NULL", Boolean.class),
                "The mapper migration fixture requires a database without a public BM25 index");
        admin.execute("CREATE SCHEMA " + schema);
        var source =
                new DriverManagerDataSource(
                        url
                                + (url.contains("?") ? "&" : "?")
                                + "currentSchema="
                                + schema
                                + ",public",
                        user,
                        password);
        Flyway.configure()
                .dataSource(source)
                .defaultSchema(schema)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        jdbc = new JdbcTemplate(source);
        transactions = new DataSourceTransactionManager(source);
        dsl = DSL.using(
                new org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy(source),
                SQLDialect.POSTGRES,
                new org.jooq.conf.Settings().withRenderSchema(false));
    }

    private <T> T mapper(Class<T> type) {
        try {
            return type.getConstructor(DSLContext.class).newInstance(dsl);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to instantiate jOOQ mapper: " + type.getName(), e);
        }
    }

    @AfterEach
    void cleanup() {
        if (admin != null) admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    @Test
    void userInsertUsesDatabasePreferencesUnlessSupplied() throws Exception {
        var users = mapper(UserMapper.class);
        var json = new ObjectMapper();
        var admin = UserDO.builder().username("admin").password("test").role("admin").build();
        users.insert(admin);
        assertEquals(json.readTree("""
                {"theme":"system","pageSize":10}
                """), json.readTree(users.selectById(admin.getId()).getPreferences()));

        var preferences = """
                {"theme":"dark","pageSize":20}
                """;
        var reader = UserDO.builder().username("reader").password("test").role("user")
                .preferences(preferences).build();
        users.insert(reader);
        assertEquals(json.readTree(preferences), json.readTree(users.selectById(reader.getId()).getPreferences()));
    }

    @Test
    void knowledgeBaseAndFirstUploadUseDatabaseDefaults() {
        var bases = mapper(KnowledgeBaseMapper.class);
        var kb = KnowledgeBaseDO.builder().name("workshop").collectionName("workshop")
                .embeddingModel("embedding").createdBy("admin").build();
        bases.insert(kb);
        assertEquals("default", bases.selectById(kb.getId()).getStorageScopeId());
        assertEquals("STRICT_ABSTAIN", bases.selectById(kb.getId()).getFallbackPolicy());
        var changed = bases.selectById(kb.getId());
        changed.setFallbackPolicy("GENERAL_FALLBACK");
        bases.updateById(changed);
        assertEquals("GENERAL_FALLBACK", bases.selectById(kb.getId()).getFallbackPolicy());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> jdbc.update("UPDATE t_knowledge_base SET fallback_policy='OPEN' WHERE id=?", kb.getId()));

        var docs = mapper(KnowledgeDocumentMapper.class);
        var doc = KnowledgeDocumentDO.builder().kbId(kb.getId()).docName("guide.txt")
                .fileUrl("guide.txt").fileType("txt").createdBy("admin").sourceType("file")
                .enabled(1).status("pending").lifecycleStatus("active").authorityTier(2)
                .parserEngine("simple").parserConfig("{}").build();
        docs.insert(doc);
        var stored = docs.selectById(doc.getId());
        assertEquals(0L, stored.getChunkVersion());
        assertEquals(0L, stored.getPublishedParseVersion());
        assertEquals(0, stored.getPendingSubtasksCount());
        assertEquals("[]", stored.getProcessingErrors());
    }

    @Test
    void ragTraceCanBeReadWhileRunningAndAfterCancellation() {
        var mapper = mapper(RagTraceMapper.class);
        var json = new ObjectMapper();
        var trace = new RagTraceRecorder(mapper, json, new com.documind.rag.dao.RagIds(dsl)).session("conv", "task", "user", "问题");
        var queries = new RagTraceQueryService(mapper, json);
        trace.start();
        trace.startStage("RETRIEVAL", "混合检索与重排", "RagRetrievalService", "retrieveRouted", Map.of());

        var page = queries.pageRuns(1, 10, null, "conv", "task", "running");
        assertEquals(1, page.getCurrent());
        assertEquals(10, page.getSize());
        assertEquals(1, page.getPages());
        var running = page.getRecords().get(0);
        var liveNodes = queries.detail(running.traceId()).nodes();
        assertEquals(List.of("ROOT", "RETRIEVAL"), liveNodes.stream().map(node -> node.nodeType()).toList());
        assertEquals("RUNNING", liveNodes.get(1).status());

        trace.finish("CANCELLED", null, 0);
        var finished = queries.detail(running.traceId());
        assertEquals("问题", finished.run().question());
        assertEquals("FAILED", finished.run().status());
        assertEquals("任务已取消", finished.nodes().get(1).errorMessage());
        assertEquals(1, queries.pageRuns(1, 10, running.traceId(), null, null, "failed").getTotal());
        assertTrue(queries.pageRuns(Integer.MAX_VALUE, 10, null, null, null, null).getRecords().isEmpty());
    }

    @Test
    void ragIdBlocksAreDisjointAcrossInstancesAndTransactionRollback() {
        var first = new com.documind.rag.dao.RagIds(dsl);
        var second = new com.documind.rag.dao.RagIds(dsl);
        var values = new java.util.HashSet<String>();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            values.add(first.nextId());
            tx.setRollbackOnly();
        });
        for (int i = 0; i < 2050; i++) {
            assertTrue(values.add(first.nextId()));
            assertTrue(values.add(second.nextId()));
        }
        assertTrue(values.stream().allMatch(id -> id.length() == 19 && Long.parseLong(id) > 0));
    }

    @Test
    void feedbackPatchesReturnVerifiedOriginalsAndExpireAsAGroup() {
        jdbc.update(
                "INSERT INTO t_knowledge_base(id,name,embedding_model,collection_name,created_by)"
                    + " VALUES ('k','test','model','space','u')");
        jdbc.update(
                """
INSERT INTO t_knowledge_document(id,kb_id,doc_name,file_url,file_type,created_by,enabled,chunk_version,published_parse_version)
VALUES ('d','k','Guide','1','txt','u',1,1,1), ('e','k','Limits','2','txt','u',1,1,1)
""");
        jdbc.update(
                """
INSERT INTO t_knowledge_chunk(id,kb_id,doc_id,chunk_index,content,created_by,start_offset,end_offset,next_chunk_id,parse_version)
VALUES ('a','k','d',0,'📦cache','u',0,6,NULL,1), ('b','k','d',1,'che72','u',3,8,NULL,1),
       ('c','k','e',0,'limit','u',0,5,NULL,1)
""");
        var service =
                new RetrievalPatchService(
                        mapper(RetrievalPatchMapper.class),
                        mapper(KnowledgeBaseMapper.class),
                        new IndexStorageLedger(dsl),
                        new ObjectMapper());
        var tx = new TransactionTemplate(transactions);
        var a = new Source("a", 1, 1, "cache");
        var b = new Source("b", 1, 0, "che72");
        var c = new Source("c", 1, 0, "limit");
        var interval = new Proposal(Kind.interval, "demo", "offline", null, null, List.of(a, b));
        String id = tx.execute(s -> service.propose("k", interval));
        assertEquals(id, tx.execute(s -> service.propose("k", interval)));
        assertTrue(service.search("k", "offline", List.of(Kind.interval), null, 5).isEmpty());
        var preview = service.search("k", "offline", List.of(Kind.interval), id, 5).get(0);
        assertEquals("📦cache72", preview.content());
        assertEquals(List.of("a", "b"), preview.contextChunkIds());
        var input = service.embeddingInput("k", id);
        var queryVector = new float[1024];
        queryVector[0] = 1;
        var values = new java.util.ArrayList<>(java.util.Collections.nCopies(1024, 0f));
        values.set(0, 1f);
        tx.executeWithoutResult(s -> service.saveEmbedding("k", id, input, values));
        tx.executeWithoutResult(s -> service.publish("k", id, true));
        assertEquals(
                "📦cache72",
                service.searchIntervals("k", "model", queryVector, 0.5, null, 5).get(0).content());
        assertTrue(
                service.searchIntervals("k", "other-model", queryVector, 0.5, null, 5).isEmpty());

        var question = new Proposal(Kind.question, "demo", "retention", null, null, List.of(c));
        String qid = tx.execute(s -> service.propose("k", question));
        tx.executeWithoutResult(s -> service.publish("k", qid, true));
        var catalog = mock(KnowledgeBaseCatalog.class);
        org.mockito.Mockito.when(catalog.requireReady("k"))
                .thenReturn(
                        new KnowledgeBaseCatalog.Scope("k", "test", "space", null, false, true));
        var props = new RagChatProperties();
        var retrieval =
                new RagRetrievalService(
                        catalog,
                        mock(EmbeddingService.class),
                        new com.documind.kb.service.impl.PgKnowledgeVectorSearchService(
                                mapper(KnowledgeChunkMapper.class),
                                new com.documind.repository.vector.config.RagVectorProperties()),
                        props,
                        mock(ConfiguredReranker.class),
                        service);
        var targets = List.of(new RagRetrievalService.Target("k", List.of("retention"), 5));
        assertTrue(retrieval.retrieveRouted(targets, () -> false).isEmpty());
        var diag = new RetrievalDiagnostics();
        var routed =
                retrieval.retrieveRouted(targets, () -> false, List.of(Kind.question), null, diag);
        var sent =
                new RagPromptBuilder(props, new ObjectMapper())
                        .evidenceBuilder("retention", null).build(routed, java.util.Map.of())
                        .citations();
        assertEquals("limit", sent.get(0).snippet());
        assertEquals("c", sent.get(0).chunkId());
        assertEquals("c", diag.positions().get(0).chunkId());
        assertEquals(1, diag.stages().get("k/feedback").size());
        jdbc.update("UPDATE t_knowledge_document SET chunk_version=2 WHERE id='e'");
        assertFalse(retrieval.retrieveRouted(targets, () -> false, List.of(Kind.question), null, diag).isEmpty());
        jdbc.update("UPDATE t_knowledge_document SET published_parse_version=2 WHERE id='e'");
        assertTrue(retrieval.retrieveRouted(targets, () -> false, List.of(Kind.question), null, diag).isEmpty());
        jdbc.update("UPDATE t_knowledge_document SET published_parse_version=1 WHERE id='e'");

        for (int index = 0; index < 4; index++) {
            var memory = new Proposal(Kind.question, "erm/sample-" + index,
                    "memory " + index, null, null, List.of(c));
            String mid = tx.execute(s -> service.propose("k", memory));
            assertEquals(index < 3, tx.execute(s -> service.publishMemory("k", mid)));
        }
        assertEquals(c, service.locateOriginal("k", List.of("a", "c"), "limit"));
        assertTrue(service.locateOriginal("other", List.of("c"), "limit") == null);

        var wiki = new Proposal(Kind.wiki, "demo", "offline", "Guide", "Retention", List.of(b, c));
        String wid = tx.execute(s -> service.propose("k", wiki));
        tx.executeWithoutResult(s -> service.publish("k", wid, true));
        assertEquals(
                List.of("che72", "limit"),
                service.search("k", "offline", List.of(Kind.wiki), null, 5).stream()
                        .map(KnowledgeVectorSearchService.Hit::content)
                        .toList());
        assertEquals(
                2, jdbc.queryForObject("SELECT count(*) FROM t_wiki_page_source", Integer.class));
        assertEquals(
                1, jdbc.queryForObject("SELECT count(*) FROM t_wiki_page_revision", Integer.class));
        jdbc.update("UPDATE t_knowledge_document SET lifecycle_status='archived' WHERE id='e'");
        assertTrue(service.search("k", "offline", List.of(Kind.wiki), null, 5).isEmpty());
        assertEquals(Boolean.TRUE, jdbc.queryForObject("SELECT dirty FROM t_wiki_page", Boolean.class));
        jdbc.update("UPDATE t_knowledge_document SET lifecycle_status='active' WHERE id='e'");
        jdbc.update("UPDATE t_wiki_page SET dirty=false");
        jdbc.update("UPDATE t_knowledge_chunk SET content='other' WHERE id='c'");
        assertTrue(service.search("k", "offline", List.of(Kind.wiki), null, 5).isEmpty());
        assertEquals(
                Boolean.TRUE, jdbc.queryForObject("SELECT dirty FROM t_wiki_page", Boolean.class));
        assertTrue(service.search("other", "offline", List.of(Kind.interval), id, 5).isEmpty());
        assertEquals(1, service.search("k", "offline", List.of(Kind.interval), null, 5).size());
        tx.executeWithoutResult(s -> service.publish("k", id, false));
        assertTrue(service.search("k", "offline", List.of(Kind.interval), null, 5).isEmpty());
    }

    @Test
    void dataSourceRunsStayScopedAndRemovingTheSourceKeepsItsDocuments() {
        jdbc.update("""
                INSERT INTO t_knowledge_base(id,name,embedding_model,collection_name,created_by)
                VALUES ('first','first','model','first','admin'), ('second','second','model','second','admin')
                """);
        var settings = new KnowledgeDataSourceService.Settings("产品手册", "urls",
                "https://example.org/guide.pdf\nhttps://example.org/guide.pdf#top", 60, false);
        var sources = mapper(KnowledgeDataSourceMapper.class);
        var runs = mapper(KnowledgeDataSourceRunMapper.class);
        var bases = mapper(KnowledgeBaseMapper.class);
        var service = new KnowledgeDataSourceService(bases, sources, runs,
                new com.documind.kb.datasource.KnowledgeDataSourceReconciliation(
                        mapper(KnowledgeDocumentMapper.class), bases,
                        mock(org.springframework.context.ApplicationEventPublisher.class)));
        var tx = new TransactionTemplate(transactions);
        var source = tx.execute(status -> service.create("first", settings));
        assertEquals("https://example.org/guide.pdf", source.addresses());
        assertEquals("queued", source.latestRun().getStatus());
        assertEquals(source.id(), service.list("first").get(0).id());
        assertTrue(service.list("second").isEmpty());
        assertThrows(com.documind.foundation.exceptions.ClientException.class,
                () -> service.history("second", source.id()));
        assertThrows(com.documind.foundation.exceptions.ClientException.class,
                () -> tx.execute(status -> service.sync("first", source.id())));

        jdbc.update("UPDATE t_knowledge_data_source_run SET status = 'running' WHERE id = ?", source.latestRun().getId());
        tx.executeWithoutResult(status -> service.finish(source.latestRun().getId(), "success", 1, 0, 0, 0, null));
        assertEquals(1, service.history("first", source.id()).get(0).getImported());
        assertNotNull(service.list("first").get(0).nextSyncAt());
        assertTrue(sources.due().isEmpty());
        jdbc.update("UPDATE t_knowledge_data_source SET next_sync_at = CURRENT_TIMESTAMP - INTERVAL '1 minute' WHERE id = ?",
                source.id());
        assertEquals(List.of(source.id()), sources.due());
        assertEquals(Boolean.TRUE, tx.execute(status -> service.queueScheduled(source.id())));
        assertEquals(Boolean.FALSE, tx.execute(status -> service.queueScheduled(source.id())));
        assertTrue(sources.due().isEmpty());
        var scheduled = service.history("first", source.id()).get(0);
        assertEquals("schedule", scheduled.getTrigger());
        jdbc.update("UPDATE t_knowledge_data_source_run SET status = 'running', started_at = CURRENT_TIMESTAMP - INTERVAL '3 hours' WHERE id = ?",
                scheduled.getId());
        assertEquals(1, runs.expireInterrupted());
        assertEquals("failed", runs.selectById(scheduled.getId()).getStatus());
        jdbc.update("""
                INSERT INTO t_knowledge_document(id,kb_id,doc_name,file_url,file_type,created_by,source_type,
                  source_location,data_source_id,schedule_enabled,enabled)
                VALUES ('guide','first','guide.pdf','object','pdf','system','url',
                  'https://example.org/guide.pdf',?,0,1)
                """, source.id());
        var documentMapper = mapper(KnowledgeDocumentMapper.class);
        var document = documentMapper.selectById("guide");
        assertEquals(source.id(), document.getDataSourceId());
        var schedule = new KnowledgeDocumentScheduleService(mapper(KnowledgeDocumentScheduleMapper.class),
                new KnowledgeScheduleProperties());
        tx.executeWithoutResult(status -> schedule.sync(null, document));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM t_knowledge_document_schedule
                WHERE doc_id = 'guide' AND enabled = 1 AND cron_expr IS NULL AND next_run_time IS NULL
                """, Integer.class));

        tx.executeWithoutResult(status -> service.delete("first", source.id()));
        var archived = documentMapper.selectById("guide");
        assertNull(archived.getDataSourceId());
        assertEquals("archived", archived.getLifecycleStatus());
        assertNotNull(archived.getMissingSince());
        assertTrue(service.list("first").isEmpty());
    }

    private final java.util.Map<String, byte[]> resourceObjects =
            new java.util.concurrent.ConcurrentHashMap<>();
    private ObjectStorageClient resourceStorage;

    private com.documind.repository.resource.ResourceCatalog catalog() {
        if (resourceStorage == null) {
            resourceStorage = mock(ObjectStorageClient.class);
            doAnswer(
                            call -> {
                                resourceObjects.put(
                                        call.getArgument(1),
                                        ((java.io.InputStream) call.getArgument(2)).readAllBytes());
                                return null;
                            })
                    .when(resourceStorage)
                    .streamPut(anyString(), anyString(), any(), anyLong(), anyString());
            when(resourceStorage.getObject(anyString(), anyString()))
                    .thenAnswer(
                            call ->
                                    new java.io.ByteArrayInputStream(
                                            resourceObjects.get(call.getArgument(1))));
            doAnswer(
                            call -> {
                                resourceObjects.remove(call.getArgument(1));
                                return null;
                            })
                    .when(resourceStorage)
                    .deleteObject(anyString(), anyString());
        }
        return new com.documind.repository.resource.ResourceCatalog(
                mapper(com.documind.repository.resource.ResourceMapper.class),
                resourceStorage,
                new RagStorageProperties(),
                new com.documind.repository.resource.ResourceProperties(),
                transactions);
    }

    private com.documind.kb.service.impl.ResourceExtractionProcessor processor() {
        return new com.documind.kb.service.impl.ResourceExtractionProcessor(
                new com.documind.kb.service.impl.DocumentAssetResolver(
                        mock(com.documind.foundation.http.PublicFileHttpClient.class),
                        new com.documind.repository.resource.ResourceProperties()),
                catalog());
    }

    @Test
    void extractionCacheAssetsSourceVersionsAndCleanupUseRealPostgres() throws Exception {
        jdbc.update(
                "INSERT INTO t_knowledge_base(id,name,embedding_model,collection_name,created_by)"
                    + " VALUES ('kb','kb','model','collection','u')");
        jdbc.update(
                "INSERT INTO t_knowledge_document(id,kb_id,doc_name,file_url,file_type,created_by)"
                    + " VALUES ('doc','kb','mixed.pdf','source-v1','pdf','u')");
        var documents = mapper(KnowledgeDocumentMapper.class);
        var extractions =
                mapper(
                        com.documind.kb.dao.mapper.KnowledgeDocumentExtractionMapper.class);
        var parser = mock(com.documind.doc.parser.DocumentExtractor.class);
        var storage = mock(FileStorageService.class);
        when(parser.normalizeEngine(any())).thenReturn("auto");
        when(parser.normalizeConfig(any())).thenReturn("{}");
        when(parser.cacheIdentity()).thenReturn("test-v1");
        byte[] image = {1, 2, 3};
        var result =
                new com.documind.doc.parser.DocumentExtraction(
                        "中文😀 ![扫描](images/page.png)\nOCR 12345",
                        "builtin",
                        java.util.Map.of("page_count", 2),
                        List.of(
                                new com.documind.doc.parser.DocumentExtraction.SourceBlock(
                                        0, 3, java.util.Map.of("type", "pdf", "page", 1))),
                        List.of(
                                new com.documind.doc.parser.DocumentExtraction.Asset(
                                        "asset",
                                        "images/page.png",
                                        "image/png",
                                        "12345",
                                        "scanned_pdf",
                                        image)));
        when(parser.extract(any(), any(), any(), any(),eq(true))).thenReturn(result);
        when(storage.openStream(anyString()))
                .thenAnswer(call -> new java.io.ByteArrayInputStream(new byte[] {9}));
        var service =
                new com.documind.kb.service.impl.KnowledgeDocumentExtractionService(
                        documents,
                        mapper(KnowledgeBaseMapper.class),
                        extractions,
                        storage,
                        parser,
                        new com.fasterxml.jackson.databind.ObjectMapper(),
                        processor(),
                        catalog(),
                        transactions);
        var original = documents.selectById("doc");
        var first = service.extract(original, false);
        assertArrayEquals(image, service.asset("doc", first.id(), "asset").content());
        assertEquals(
                first.document().markdown(),
                service.extract(original, false).document().markdown());
        verify(parser, times(1)).extract(any(), any(), any(), any(),eq(true));
        assertFalse(extractions.selectById(first.id()).getResultJson().contains("AQID"));
        assertTrue(first.document().markdown().contains("resource://"));
        assertEquals(1, resourceObjects.size());
        assertEquals(
                0,
                jdbc.queryForObject(
                        "SELECT count(*) FROM t_knowledge_document_asset WHERE content IS NOT NULL",
                        Integer.class));
        assertThrows(
                com.documind.foundation.exceptions.ClientException.class,
                () -> service.asset("foreign", first.id(), "asset"));
        String historicalAssetId = "a".repeat(64);
        jdbc.update("""
                INSERT INTO t_knowledge_document_asset (extraction_id, id, mime_type, content)
                VALUES (?, ?, ?, ?)
                """, first.id(), historicalAssetId, "image/png", image);
        assertArrayEquals(image, service.asset("doc", first.id(), historicalAssetId).content());
        when(parser.extract(any(), any(), any(), any(),eq(true)))
                .thenThrow(new IllegalStateException("parse failed"));
        assertThrows(IllegalStateException.class, () -> service.extract(original, true));
        assertEquals(
                first.document().markdown(),
                service.extract(original, false).document().markdown());
        doReturn(result).when(parser).extract(any(), any(), any(), any(),eq(true));
        var candidate = documents.selectById("doc");
        candidate.setFileUrl("source-v2");
        assertNotEquals(first.id(), service.extract(candidate, false).id());
        assertEquals("source-v1", documents.selectById("doc").getFileUrl());
        assertEquals(
                2,
                jdbc.queryForObject(
                        "SELECT count(*) FROM t_knowledge_document_extraction", Integer.class));
        extractions.deleteKnowledgeBase("kb");
        assertEquals(
                0,
                jdbc.queryForObject(
                        "SELECT count(*) FROM t_knowledge_document_asset", Integer.class));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DOCUMIND_DOCREADER_TEST_ADDR", matches = ".+")
    void mixedPdfTravelsThroughRealGrpcOcrPersistenceAndAssetRead() throws Exception {
        jdbc.update(
                "INSERT INTO t_knowledge_base(id,name,embedding_model,collection_name,created_by)"
                    + " VALUES ('kb','kb','model','collection','u')");
        jdbc.update(
                "INSERT INTO t_knowledge_document(id,kb_id,doc_name,file_url,file_type,created_by)"
                    + " VALUES ('doc','kb','mixed.pdf','source','pdf','u')");
        byte[] bytes;
        try (var fixture = new ClassPathResource("fixtures/mixed.pdf").getInputStream()) {
            bytes = fixture.readAllBytes();
        }
        var properties = new com.documind.doc.parser.DocumentParsingProperties();
        properties.setAddress(System.getenv("DOCUMIND_DOCREADER_TEST_ADDR"));
        properties.setApiKey(System.getenv().getOrDefault("DOCUMIND_DOCREADER_TEST_API_KEY", ""));
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var builtin = new com.documind.doc.parser.BuiltinParserEngine(properties, json);
        var parser =
                new com.documind.doc.parser.DocumentExtractor(
                        new com.documind.doc.parser.ParserEngineRegistry(List.of(builtin)),
                        properties,
                        json,
                        new com.documind.doc.parser.ExtractionNormalizer());
        try {
            var storage = mock(FileStorageService.class);
            when(storage.openStream("source"))
                    .thenAnswer(call -> new java.io.ByteArrayInputStream(bytes));
            var documents = mapper(KnowledgeDocumentMapper.class);
            var service =
                    new com.documind.kb.service.impl.KnowledgeDocumentExtractionService(
                            documents,
                            mapper(KnowledgeBaseMapper.class),
                            mapper(
                                    com.documind.kb.dao.mapper.KnowledgeDocumentExtractionMapper
                                            .class),
                            storage,
                            parser,
                            new com.fasterxml.jackson.databind.ObjectMapper(),
                            processor(),
                            catalog(),
                            transactions);
            var result = service.extract(documents.selectById("doc"), false);
            assertTrue(result.document().markdown().contains("789"));
            assertFalse(result.document().markdown().contains("12345"));
            String sourceHash = com.documind.doc.parser.ExtractionResults.sha256(bytes);
            assertEquals(sourceHash, result.document().metadata().get("source_sha256"));
            assertTrue(
                    result.document().sourceBlocks().stream()
                            .allMatch(
                                    block ->
                                            sourceHash.equals(block.locator().get("source_hash"))));
            assertEquals(1, result.document().metadata().get("scanned_page_count"));
            var asset = result.document().assets().get(0);
            assertTrue(service.asset("doc", result.id(), asset.id()).content().length > 100);
            assertTrue(
                    result.document().sourceBlocks().stream()
                            .anyMatch(block -> block.locator().get("page").equals(2)));
            assertEquals(result.id(), service.extract(documents.selectById("doc"), false).id());
            verify(storage, times(1)).openStream("source");
            assertEquals(true,result.document().metadata().get("ocr_deferred"));
            var chunkMapper=mapper(KnowledgeChunkMapper.class);
            var jobMapper=mapper(com.documind.kb.dao.mapper.DocumentImageTaskMapper.class);
            var baseMapper=mapper(KnowledgeBaseMapper.class);
            var logMapper=mapper(com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper.class);
            var scheduleProps=new com.documind.kb.config.KnowledgeScheduleProperties();
            var taskService=new com.documind.kb.service.impl.KnowledgeDocumentTaskService(documents,logMapper,mapper(com.documind.kb.dao.mapper.KnowledgeDocumentScheduleMapper.class),scheduleProps,baseMapper,mock(com.documind.kb.schedule.ScheduleStateManager.class),pipelineStages());
            var transaction=new org.springframework.transaction.support.TransactionTemplate(transactions);
            var event=taskService.prepare(documents.selectById("doc"),"u");transaction.executeWithoutResult(status->taskService.accept(event));
            var claim=transaction.execute(status->taskService.claim(event));
            var source=new com.documind.doc.parser.SourceIndex(result.document());
            int length=result.document().markdown().codePointCount(0,result.document().markdown().length());
            var parent=com.documind.kb.dao.entity.KnowledgeChunkDO.builder().id("text-parent").kbId("kb").docId("doc").chunkIndex(0).enabled(1).content(result.document().markdown()).contentHash("hash").chunkType("text")
                .sourceLocators(json.writeValueAsString(source.locators(0,length))).startOffset(0).endOffset(length).parseVersion(event.getTaskVersion()).createdBy("u").build();
            var embedModel=mock(com.documind.repository.embedding.EmbeddingService.class);
            when(embedModel.embedBatch(anyList(),eq("model"))).thenAnswer(call->{List<String> texts=call.getArgument(0);return texts.stream().map(text->{var vector=new java.util.ArrayList<Float>(java.util.Collections.nCopies(1024,0f));vector.set(0,1f);return (List<Float>)vector;}).toList();});
            var embedding=new com.documind.repository.embedding.ChunkEmbeddingService(embedModel);
            var vectors=new com.documind.repository.vector.pg.PgVectorStoreService(dsl,json);
            var vectorProperties=new com.documind.repository.vector.config.RagVectorProperties();
            var models=new com.documind.repository.embedding.config.AiModelProperties();var imageProperties=new com.documind.kb.multimodal.ImageEnrichmentProperties();imageProperties.setOcrLanguage("eng");
            var recognition=new com.documind.kb.multimodal.ImageRecognition(catalog(),mock(com.documind.foundation.http.PublicFileHttpClient.class),parser,mock(com.documind.repository.chat.ChatClient.class),models,imageProperties,json);
            var queue=mock(com.documind.foundation.mq.producer.MessageQueueProducer.class);
            var pipelineConfig = new com.documind.kb.service.impl.ChunkEnrichmentProperties();
            var post = postprocessFixture(mock(com.documind.repository.chat.ChatClient.class), pipelineConfig);
            var images = new com.documind.kb.multimodal.ImageEnrichmentService(jobMapper, documents, baseMapper,
                    chunkMapper, logMapper, taskService, imageProperties, recognition, embedding,
                    vectors, vectorProperties, json, transactions, queue, post);
            wirePipeline(images, pipelineConfig);
            org.springframework.test.util.ReflectionTestUtils.setField(images,"topic","image-test");
            var writer=new com.documind.kb.service.impl.KnowledgeDocumentIndexWriter(documents,chunkMapper,vectors,taskService,baseMapper,images);
            wirePipeline(writer,pipelineConfig);org.springframework.test.util.ReflectionTestUtils.setField(writer,"postprocessing",post);
            claim.document().setFileHash(sourceHash);
            org.springframework.test.util.ReflectionTestUtils.setField(writer, "embeddings", embedding);
            writer.process(claim.document(), baseMapper.selectById("kb"), List.of(parent), claim.task(), result);
            assertEquals("running",documents.selectById("doc").getStatus());
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk WHERE deleted=0",Integer.class));
            var job=jobMapper.forDocument("doc").get(0);assertEquals("pending",job.getStatus());
            verifyNoInteractions(queue);images.dispatch();verify(queue).send(eq("image-test"),eq(job.getId()),anyString(),any());
            images.process(job.getId());
            assertEquals("success",jobMapper.find(job.getId()).getStatus(),jobMapper.find(job.getId()).getErrorMessage());
            assertEquals("completed",documents.selectById("doc").getStatus());
            assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk WHERE deleted=0",Integer.class));
            var ocr=jdbc.queryForMap("SELECT content,parent_chunk_id,source_locators::text AS locations FROM t_knowledge_chunk WHERE chunk_type='image_ocr' AND deleted=0");
            assertTrue(ocr.get("content").toString().contains("12345"));assertEquals("text-parent",ocr.get("parent_chunk_id"));
            var locations=json.readTree(ocr.get("locations").toString());assertTrue(locations.size()>0);
            assertTrue(locations.get(0).has("bbox"));assertEquals(2,locations.get(0).get("page").asInt());assertEquals(sourceHash,locations.get(0).get("source_hash").asText());
            assertEquals("unconfigured",json.readTree(jobMapper.find(job.getId()).getResultJson()).get("caption_status").asText());
            images.process(job.getId());assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_vector",Integer.class));
            var hits=chunkMapper.searchVectors("collection","[1"+",0".repeat(1023)+"]",10);assertTrue(hits.stream().anyMatch(hit->hit.content().contains("12345") && hit.sourceLocators().contains("bbox")));
            jdbc.update("UPDATE t_knowledge_chunk SET enabled=0 WHERE id='text-parent'");assertTrue(chunkMapper.searchVectors("collection","[1"+",0".repeat(1023)+"]",10).isEmpty());
            byte[] preview=builtin.renderPage(new java.io.ByteArrayInputStream(bytes),"mixed.pdf",2);assertEquals((byte)0xff,preview[0]);assertEquals((byte)0xd8,preview[1]);

        } finally {
            parser.shutdown();
            builtin.close();
        }
    }

    @Test
    void historyPreservesTurnOrderingAndSummaryVersionChecks() {
        jdbc.update(
                "INSERT INTO t_conversation (id, conversation_id, user_id, title) VALUES"
                    + " ('c','chat','u','title')");
        for (int turn = 1; turn <= 3; turn++) {
            jdbc.update(
                    """
INSERT INTO t_message (id, conversation_id, user_id, role, content)
VALUES (?, 'chat', 'u', 'user', 'question'), (?, 'chat', 'u', 'assistant', 'answer')
""",
                    "q" + turn,
                    "a" + turn);
            jdbc.update(
                    """
INSERT INTO t_chat_task (id, user_id, conversation_id, request_id, request_fingerprint,
                         user_message_id, assistant_message_id, status, deadline_at, create_time, finished_at)
VALUES (?, 'u', 'chat', ?, 'fingerprint', ?, ?, ?, CURRENT_TIMESTAMP + INTERVAL '1 day',
        TIMESTAMP '2025-01-01' + ? * INTERVAL '1 day',
        CASE WHEN ? = 3 THEN NULL ELSE CURRENT_TIMESTAMP END)
""",
                    "t" + turn,
                    "r" + turn,
                    "q" + turn,
                    "a" + turn,
                    turn == 3 ? "RUNNING" : "SUCCESS",
                    turn,
                    turn);
        }
        var store = new RagHistoryStore(mapper(RagHistoryMapper.class), transactions, new com.documind.rag.dao.RagIds(dsl));
        var history = store.load("u", "chat", "t3", 1);
        assertEquals("t2", history.turns().get(0).taskId());
        assertEquals("t1", history.olderTurns().get(0).taskId());
        assertTrue(store.saveSummary("u", "chat", "t3", 0, "t1", "first"));
        assertFalse(store.saveSummary("u", "chat", "t3", 1, "t1", "same turn"));
        assertTrue(store.saveSummary("u", "chat", "t3", 1, "t2", "second"));
        assertEquals("second", store.load("u", "chat", "t3", 1).summary().content());
    }

    @Test
    void knowledgeQueriesKeepEligibilityAndFileCleanupRules() {
        jdbc.update(
                """
INSERT INTO t_knowledge_base (id, name, embedding_model, collection_name, created_by,
                              init_status, next_init_time)
VALUES ('kb','kb','model','collection','u','failed',CURRENT_TIMESTAMP)
""");
        var bases = mapper(KnowledgeBaseMapper.class);
        assertEquals(List.of("kb"), bases.selectDueInitialization());
        Date lease = new Date(System.currentTimeMillis() + 60_000);
        assertEquals(1, bases.claimInitialization("kb", lease));
        bases.finishInitialization("kb", lease, "ready", null, null);
        assertEquals("ready", bases.selectIncludingDeleted("kb").getInitStatus());
        jdbc.update(
                """
INSERT INTO t_knowledge_document (id, kb_id, doc_name, file_url, file_type, created_by)
VALUES ('doc','kb','doc','current','txt','u')
""");
        jdbc.update(
                """
                INSERT INTO t_knowledge_chunk (id, kb_id, doc_id, chunk_index, content, created_by, parse_version)
                VALUES ('chunk','kb','doc',0,'content','u',0)
                """);
        String vector = "[1" + ",0".repeat(1023) + "]";
        jdbc.update(
                """
                INSERT INTO t_knowledge_vector (id, collection_name, content, metadata, embedding)
                VALUES ('chunk','collection','content','{"doc_id":"doc"}',CAST(? AS vector))
                """,
                vector);
        var chunks = mapper(KnowledgeChunkMapper.class);
        assertEquals("chunk", chunks.searchVectors("collection", vector, 1).get(0).id());
        jdbc.update("UPDATE t_knowledge_chunk SET enabled = 0 WHERE id = 'chunk'");
        assertTrue(chunks.searchVectors("collection", vector, 1).isEmpty());

        FileStorageService storage = mock(FileStorageService.class);
        var cleanup =
                new KnowledgeFileCleanupService(
                        mapper(KnowledgeFileCleanupMapper.class),
                        storage,
                        transactions,
                        new KnowledgeScheduleProperties());
        cleanup.retire("doc", "current");
        cleanup.retire("doc", "obsolete");
        assertEquals(1, cleanup.cleanDocument("doc"));
        verify(storage).deleteByUrl("obsolete");
        verify(storage, never()).deleteByUrl("current");
    }

    @Test
    void maintenanceMappersOnlyRemoveExpiredUnreferencedRows() {
        var logs = mapper(BizChangeLogMapper.class);
        jdbc.update(
                """
                INSERT INTO t_biz_change_log (id, biz_type, biz_id, operation_type, create_time)
                VALUES ('old','test','id','CREATE',CURRENT_TIMESTAMP-INTERVAL '181 days'),
                       ('new','test','id','CREATE',CURRENT_TIMESTAMP)
                """);
        new AuditRetentionJob(logs, transactions, true, 180, "0 17 2 * * *").clean();
        assertEquals(
                List.of("new"), jdbc.queryForList("SELECT id FROM t_biz_change_log", String.class));

        var assets = mapper(AvatarAssetMapper.class);
        String old = "avatars/42/" + UUID.randomUUID() + ".png";
        String live = "avatars/42/" + UUID.randomUUID() + ".png";
        assets.insertAsset(old, "42", "old-url");
        assets.insertAsset(live, "42", "live-url");
        jdbc.update(
                "UPDATE t_user_avatar_asset SET create_time = CURRENT_TIMESTAMP - INTERVAL '2"
                    + " days'");
        jdbc.update(
                """
                INSERT INTO t_user (id, username, password, role, avatar_key)
                VALUES ('42','test','unused','user',?)
                """,
                live);
        var storage = mock(ObjectStorageClient.class);
        var properties = new RagStorageProperties();
        new AvatarCleanupJob(assets, transactions, storage, properties).clean();
        verify(storage).deleteAsset(properties.getAssetBucket(), old, Duration.ofSeconds(2));
        assertEquals(
                List.of(live),
                jdbc.queryForList("SELECT object_key FROM t_user_avatar_asset", String.class));
    }

    @Test
    void resourceHandlesDeduplicateWithinScopeAndCleanupHonorsEveryOwner() {
        var catalog = catalog();
        byte[] bytes = {1, 2, 3};
        var first =
                catalog.storeBytes(
                        "kb:one", bytes, "page.png", "image/png", "extracted-images", true);
        var reused =
                catalog.storeBytes(
                        "kb:one", bytes, "other.png", "image/png", "extracted-images", true);
        var isolated =
                catalog.storeBytes(
                        "kb:two", bytes, "page.png", "image/png", "extracted-images", true);
        assertEquals(first.reference(), reused.reference());
        assertNotEquals(first.reference(), isolated.reference());
        assertTrue(first.reference().matches("resource://[A-Za-z0-9_-]{22}"));
        assertEquals(2, resourceObjects.size());
        catalog.bind(first.reference(), "knowledge_document", "one", "extracted_image", "v1", null);
        catalog.bind(first.reference(), "knowledge_document", "two", "extracted_image", "v1", null);
        jdbc.update(
                "UPDATE t_stored_resource SET orphan_after=CURRENT_TIMESTAMP-INTERVAL '2 hours'");
        catalog.release("knowledge_document", "one");
        catalog.cleanup();
        assertArrayEquals(bytes, catalog.bytes(first.reference(), 100));
        assertFalse(resourceObjects.containsKey(isolated.getObjectKey()));
        catalog.release("knowledge_document", "two");
        assertEquals(1, catalog.cleanup());
        assertTrue(resourceObjects.isEmpty());
        assertThrows(RuntimeException.class, () -> catalog.require(first.reference()));
    }

    @Test
    void temporaryResourcesAndFailedObjectDeletesAreRecoverable() {
        var catalog = catalog();
        byte[] bytes = {1};
        var first = catalog.storeBytes("user:u", bytes, "a.png", "image/png", "chat-images", false);
        var second =
                catalog.storeBytes("user:u", bytes, "b.png", "image/png", "chat-images", false);
        assertNotEquals(first.reference(), second.reference());
        catalog.bind(
                first.reference(),
                "temporary_document",
                "a",
                "attachment",
                "",
                new Date(System.currentTimeMillis() + 60_000));
        jdbc.update(
                "UPDATE t_stored_resource SET orphan_after=CURRENT_TIMESTAMP-INTERVAL '2 hours'");
        jdbc.update(
                "UPDATE t_resource_binding SET expires_at=CURRENT_TIMESTAMP-INTERVAL '1 second'");
        doThrow(new IllegalStateException("object store unavailable"))
                .when(resourceStorage)
                .deleteObject(anyString(), anyString());
        assertEquals(0, catalog.cleanup());
        assertEquals(
                2,
                jdbc.queryForObject(
                        "SELECT count(*) FROM t_stored_resource WHERE state='deleting'",
                        Integer.class));
        doAnswer(
                        call -> {
                            resourceObjects.remove(call.getArgument(1));
                            return null;
                        })
                .when(resourceStorage)
                .deleteObject(anyString(), anyString());
        assertEquals(2, catalog.cleanup());
        assertTrue(resourceObjects.isEmpty());
    }

    @Test
    void catalogCleanupCannotDeleteResourceClaimedDuringCandidateSelection() throws Exception {
        var catalog = catalog();
        var resource =
                catalog.storeBytes(
                        "kb:one", new byte[] {1}, "a.png", "image/png", "extracted-images", true);
        jdbc.update(
                "UPDATE t_stored_resource SET orphan_after=CURRENT_TIMESTAMP-INTERVAL '2 hours'");
        var real = mapper(com.documind.repository.resource.ResourceMapper.class);
        var intercepted = spy(real);
        var selected = new java.util.concurrent.CountDownLatch(1);
        var bound = new java.util.concurrent.CountDownLatch(1);
        doAnswer(
                        call -> {
                            var candidates = real.cleanupCandidates();
                            selected.countDown();
                            assertTrue(bound.await(5, java.util.concurrent.TimeUnit.SECONDS));
                            return candidates;
                        })
                .when(intercepted)
                .cleanupCandidates();
        var cleaner =
                new com.documind.repository.resource.ResourceCatalog(
                        intercepted,
                        resourceStorage,
                        new RagStorageProperties(),
                        new com.documind.repository.resource.ResourceProperties(),
                        transactions);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var cleaning = executor.submit(cleaner::cleanup);
            assertTrue(selected.await(5, java.util.concurrent.TimeUnit.SECONDS));
            catalog.bind(
                    resource.reference(),
                    "knowledge_document",
                    "late-owner",
                    "extracted_image",
                    "v1",
                    null);
            bound.countDown();
            assertEquals(0, cleaning.get(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("active", catalog.require(resource.reference()).getState());
        } finally {
            bound.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void chatDocumentsKeepSourceInMetadataAndExtractedImagesInMarkdownWithPrivateAccessAndExpiry()
            throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var parseProperties = new com.documind.doc.parser.DocumentParsingProperties();
        var parser =
                new com.documind.doc.parser.DocumentExtractor(
                        new com.documind.doc.parser.ParserEngineRegistry(
                                List.of(
                                        new com.documind.doc.parser.SimpleParserEngine(
                                                json, parseProperties))),
                        parseProperties,
                        json,
                        new com.documind.doc.parser.ExtractionNormalizer());
        var attachmentMapper =
                mapper(com.documind.rag.attachment.ChatAttachmentMapper.class);
        var catalog = catalog();
        var models = new com.documind.repository.embedding.config.AiModelProperties();
        var candidate =
                new com.documind.repository.embedding.config.AiModelProperties.ChatModelCandidate();
        candidate.setId("vision");
        candidate.setSupportsImages(true);
        models.getChat().setDefaultModel("vision");
        models.getChat().setCandidates(List.of(candidate));
        var service =
                new com.documind.rag.attachment.ChatAttachmentService(
                        attachmentMapper,
                        catalog,
                        processor(),
                        parser,
                        new com.documind.repository.resource.ResourceProperties(),
                        json,
                        models,
                        transactions,
                        new com.documind.rag.config.RagChatProperties(), new com.documind.rag.dao.RagIds(dsl));
        jdbc.update(
                "INSERT INTO t_user(id,username,password,role) VALUES"
                    + " ('u','owner','unused','user'),('other','other','unused','user'),('admin','admin','unused','admin')");
        jdbc.update(
                "INSERT INTO t_conversation(id,conversation_id,user_id,title) VALUES"
                    + " ('c','chat','u','test')");
        jdbc.update(
                "INSERT INTO t_message(id,conversation_id,user_id,role,content) VALUES"
                    + " ('q1','chat','u','user','分析附件')");
        var access =
                new com.documind.rag.attachment.ResourceAccessService(
                        catalog,
                        mapper(com.documind.identity.dao.mapper.UserMapper.class),
                        mapper(KnowledgeDocumentMapper.class),
                        mapper(KnowledgeBaseMapper.class),
                        attachmentMapper,
                        mapper(com.documind.rag.dao.mapper.ChatMessageMapper.class),
                        mapper(com.documind.rag.dao.mapper.ConversationMapper.class));
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(
                new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB),
                "png",
                png);
        String inline =
                "data:image/png;base64,"
                        + java.util.Base64.getEncoder().encodeToString(png.toByteArray());
        try {
            var doc =
                    service.upload(
                            "u",
                            new org.springframework.mock.web.MockMultipartFile(
                                    "file",
                                    "合同.md",
                                    "text/markdown",
                                    ("合同金额 12345\n![插图](" + inline + ")")
                                            .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            assertEquals("ready", doc.status());
            assertEquals("document", doc.kind());
            var extraction = service.extraction("u", doc.id());
            assertTrue(extraction.markdown().contains("resource://"));
            assertFalse(extraction.markdown().contains(doc.url()));
            assertFalse(extraction.markdown().contains("base64"));
            var imageRef = extraction.assets().get(0).originalRef();
            assertNotEquals(doc.url(), imageRef);
            assertEquals(2, resourceObjects.size());
            assertEquals(
                    catalog.require(doc.url()).getHandle(),
                    access.require("u", doc.url()).getHandle());
            assertAuthenticatedResource(catalog, access, catalog.require(imageRef).getHandle(), png.toByteArray());
            assertThrows(RuntimeException.class, () -> access.require("other", imageRef));
            assertThrows(RuntimeException.class, () -> access.require("admin", imageRef));
            assertThrows(
                    RuntimeException.class,
                    () -> service.bindMessage("other", List.of(doc.id()), "chat", "q1"));
            var accepted =
                    new org.springframework.transaction.support.TransactionTemplate(transactions)
                            .execute(
                                    status ->
                                            service.bindMessage(
                                                    "u", List.of(doc.id()), "chat", "q1"));
            assertEquals(doc.url(), accepted.get(0).url());
            assertThrows(
                    RuntimeException.class,
                    () -> service.bindMessage("u", List.of(doc.id()), "chat", "q1"));
            var context = service.context("u", "chat", "q1");
            assertTrue(context.text().contains("12345"));
            assertTrue(context.imageRefs().isEmpty());
            var image =
                    service.upload(
                            "u",
                            new org.springframework.mock.web.MockMultipartFile(
                                    "file", "粘贴.png", "image/png", png.toByteArray()));
            assertEquals("image", image.kind());
            assertNull(attachmentMapper.find(image.id()).getExtractionJson());
            new org.springframework.transaction.support.TransactionTemplate(transactions)
                    .execute(status -> service.bindMessage("u", List.of(image.id()), "chat", "q1"));
            assertNull(attachmentMapper.find(image.id()).getExpiresAt());
            var multimodal = service.context("u", "chat", "q1");
            assertEquals(List.of(image.url()), multimodal.imageRefs());
            assertEquals(List.of("粘贴.png"), multimodal.imageNames());
            var outbound =
                    service.withImages(
                            List.of(
                                    new com.documind.repository.chat.ChatMessage(
                                            com.documind.repository.chat.ChatMessage.Role.USER,
                                            "分析")),
                            multimodal);
            assertTrue(outbound.get(0).imageUrls().get(0).startsWith("data:image/png;base64,"));
            assertFalse(outbound.get(0).content().contains(image.url()));
            jdbc.update(
                    "UPDATE t_chat_attachment SET expires_at=CURRENT_TIMESTAMP-INTERVAL '1 second'"
                        + " WHERE id=?",
                    doc.id());
            jdbc.update(
                    "UPDATE t_resource_binding SET expires_at=CURRENT_TIMESTAMP-INTERVAL '1 second'"
                        + " WHERE owner_id IN (?,?) AND handle<>?",
                    doc.id(),
                    "q1",
                    com.documind.repository.resource.ResourceCatalog.handle(image.url()));
            service.expire();
            assertNull(attachmentMapper.find(doc.id()).getExtractionJson());
            assertEquals("expired", attachmentMapper.find(doc.id()).getStatus());
            assertThrows(RuntimeException.class, () -> access.require("u", imageRef));
            assertThrows(RuntimeException.class, () -> service.extraction("u", doc.id()));
            assertEquals(List.of(image.url()), service.context("u", "chat", "q1").imageRefs());
            assertTrue(service.context("u", "chat", "q1").text().isEmpty());
            service.deleteConversation("u", "chat");
            assertThrows(RuntimeException.class, () -> access.require("u", image.url()));
            jdbc.update(
                    "UPDATE t_stored_resource SET orphan_after=CURRENT_TIMESTAMP-INTERVAL '2"
                        + " hours'");
            catalog.cleanup();
            assertTrue(resourceObjects.isEmpty());
        } finally {
            parser.shutdown();
        }
    }

    private void assertAuthenticatedResource(
            com.documind.repository.resource.ResourceCatalog catalog,
            com.documind.rag.attachment.ResourceAccessService access,
            String handle,
            byte[] expected) throws Exception {
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new com.documind.rag.controller.ResourceController(catalog, access)).build();
        var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                "/resources/" + handle + "/content");
        com.documind.foundation.context.UserContext.set(
                com.documind.foundation.context.LoginUser.builder().userId("u").build());
        try {
            var response = mvc.perform(request).andReturn().getResponse();
            assertEquals(200, response.getStatus());
            assertArrayEquals(expected, response.getContentAsByteArray());
            assertEquals("private, no-store", response.getHeader("Cache-Control"));
        } finally {
            com.documind.foundation.context.UserContext.clear();
        }
        assertEquals(404, mvc.perform(request).andReturn().getResponse().getStatus());
    }

    @Test
    @EnabledIfEnvironmentVariable(
            named = "DOCUMIND_RESOURCE_TEST_S3",
            matches = "http://localhost:19000")
    void realPrivateObjectStorageServesAuthenticatedResourceWithoutPersistingHttpUrls()
            throws Exception {
        String endpoint = System.getenv("DOCUMIND_RESOURCE_TEST_S3");
        var credentials =
                software.amazon.awssdk.auth.credentials.StaticCredentialsProvider.create(
                        software.amazon.awssdk.auth.credentials.AwsBasicCredentials.create(
                                "resource-test-key", "resource-test-secret"));
        var configuration =
                software.amazon.awssdk.services.s3.S3Configuration.builder()
                        .pathStyleAccessEnabled(true)
                        .build();
        var props = new RagStorageProperties();
        props.setResourceBucket(
                "resource-contract-" + UUID.randomUUID().toString().replace("-", ""));
        var properties = new com.documind.repository.resource.ResourceProperties();
        try (var s3 =
                        software.amazon.awssdk.services.s3.S3Client.builder()
                                .endpointOverride(java.net.URI.create(endpoint))
                                .region(software.amazon.awssdk.regions.Region.US_EAST_1)
                                .serviceConfiguration(configuration)
                                .credentialsProvider(credentials)
                                .build();
                var signer =
                        software.amazon.awssdk.services.s3.presigner.S3Presigner.builder()
                                .endpointOverride(java.net.URI.create(endpoint))
                                .region(software.amazon.awssdk.regions.Region.US_EAST_1)
                                .serviceConfiguration(configuration)
                                .credentialsProvider(credentials)
                                .build()) {
            var objects =
                    new com.documind.repository.storage.spi.s3.S3ObjectStorageClientImpl(
                            s3, signer, props);
            objects.createBucket(props.getResourceBucket());
            var catalog =
                    new com.documind.repository.resource.ResourceCatalog(
                            mapper(
                                    com.documind.repository.resource.ResourceMapper.class),
                            objects,
                            props,
                            properties,
                            transactions);
            var png = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(
                    new java.awt.image.BufferedImage(
                            2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB),
                    "png",
                    png);
            var resource =
                    catalog.storeBytes(
                            "user:u",
                            png.toByteArray(),
                            "image.png",
                            "image/png",
                            "chat-images",
                            false);
            try {
                jdbc.update(
                        "INSERT INTO t_user(id,username,password,role) VALUES"
                            + " ('u','resource-owner','unused','user')");
                jdbc.update(
                        "INSERT INTO"
                            + " t_chat_attachment(id,user_id,name,file_type,mime_type,size,file_hash,resource_ref,kind,status,expires_at)"
                            + " VALUES"
                            + " ('a','u','image.png','png','image/png',?,?,?,'image','ready',CURRENT_TIMESTAMP+INTERVAL"
                            + " '1 day')",
                        png.size(),
                        resource.getContentHash(),
                        resource.reference());
                catalog.bind(
                        resource.reference(),
                        "temporary_document",
                        "a",
                        "attachment",
                        "",
                        new Date(System.currentTimeMillis() + 60_000));
                var access =
                        new com.documind.rag.attachment.ResourceAccessService(
                                catalog,
                                mapper(
                                        com.documind.identity.dao.mapper.UserMapper.class),
                                mapper(KnowledgeDocumentMapper.class),
                                mapper(KnowledgeBaseMapper.class),
                                mapper(
                                        com.documind.rag.attachment.ChatAttachmentMapper.class),
                                mapper(
                                        com.documind.rag.dao.mapper.ChatMessageMapper.class),
                                mapper(
                                        com.documind.rag.dao.mapper.ConversationMapper.class));
                assertAuthenticatedResource(catalog, access, resource.getHandle(), png.toByteArray());
                var http = java.net.http.HttpClient.newHttpClient();
                var anonymous =
                        http.send(
                                java.net.http.HttpRequest.newBuilder(
                                                java.net.URI.create(
                                                        endpoint
                                                                + "/"
                                                                + props.getResourceBucket()
                                                                + "/"
                                                                + resource.getObjectKey()))
                                        .GET()
                                        .build(),
                                java.net.http.HttpResponse.BodyHandlers.discarding());
                assertTrue(anonymous.statusCode() == 403 || anonymous.statusCode() == 401);
                assertEquals(
                        resource.reference(),
                        jdbc.queryForObject(
                                "SELECT resource_ref FROM t_chat_attachment WHERE id='a'",
                                String.class));
                assertFalse(
                        jdbc.queryForObject(
                                        "SELECT object_key FROM t_stored_resource", String.class)
                                .contains("http"));
                jdbc.update("UPDATE t_user SET deleted=1 WHERE id='u'");
                assertThrows(com.documind.foundation.exceptions.ClientException.class,
                        () -> access.require("u", resource.reference()));
            } finally {
                objects.deleteObject(props.getResourceBucket(), resource.getObjectKey());
                s3.deleteBucket(request -> request.bucket(props.getResourceBucket()));
            }
        }
    }
    private com.documind.kb.multimodal.ImageEnrichmentService imageFixture(com.documind.kb.multimodal.ImageRecognition recognition) {
        jdbc.update("INSERT INTO t_knowledge_base(id,name,embedding_model,collection_name,created_by) VALUES ('image-kb','images','model','images','u')");
        jdbc.update("INSERT INTO t_knowledge_document(id,kb_id,doc_name,file_url,file_type,created_by,status,enabled,chunk_version,published_parse_version,chunk_task_id) VALUES ('image-doc','image-kb','scan.pdf','source','pdf','u','running',1,1,1,'image-task')");
        jdbc.update("INSERT INTO t_knowledge_document_chunk_log(id,doc_id,task_version,status,start_time,deadline) VALUES ('image-task','image-doc',1,'running',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP+INTERVAL '1 hour')");
        jdbc.update("INSERT INTO t_knowledge_chunk(id,kb_id,doc_id,chunk_index,content,created_by,parse_version) VALUES ('parent','image-kb','image-doc',0,'base text','u',1)");
        jdbc.update("INSERT INTO t_document_image_task(id,doc_id,kb_id,task_id,parse_version,parent_chunk_id,image_ref,image_key,source_type) VALUES ('image-job','image-doc','image-kb','image-task',1,'parent','resource://AAAAAAAAAAAAAAAAAAAAAA','image-key','scanned_pdf')");
        var taskService=new com.documind.kb.service.impl.KnowledgeDocumentTaskService(mapper(KnowledgeDocumentMapper.class),mapper(com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper.class),mapper(com.documind.kb.dao.mapper.KnowledgeDocumentScheduleMapper.class),new com.documind.kb.config.KnowledgeScheduleProperties(),mapper(KnowledgeBaseMapper.class),mock(com.documind.kb.schedule.ScheduleStateManager.class),pipelineStages());
        var props=new com.documind.kb.multimodal.ImageEnrichmentProperties();props.setMaxRetries(1);
        var enrichment = new com.documind.kb.service.impl.ChunkEnrichmentProperties();
        var post = postprocessFixture(mock(com.documind.repository.chat.ChatClient.class), enrichment);
        var service=new com.documind.kb.multimodal.ImageEnrichmentService(mapper(com.documind.kb.dao.mapper.DocumentImageTaskMapper.class),mapper(KnowledgeDocumentMapper.class),mapper(KnowledgeBaseMapper.class),mapper(KnowledgeChunkMapper.class),mapper(com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper.class),taskService,props,recognition,mock(com.documind.repository.embedding.ChunkEmbeddingService.class),mock(com.documind.repository.vector.VectorStoreService.class),new com.documind.repository.vector.config.RagVectorProperties(),new com.fasterxml.jackson.databind.ObjectMapper(),transactions,mock(com.documind.foundation.mq.producer.MessageQueueProducer.class), post);
        wirePipeline(service, enrichment);
        return service;
    }
    @Test void imageFailuresRetryWithBackoffAndFinalizeInsteadOfLeavingDocumentRunningForever() {
        var recognition=mock(com.documind.kb.multimodal.ImageRecognition.class);when(recognition.recognize(any())).thenThrow(new IllegalStateException("provider offline"));
        var service=imageFixture(recognition);var jobs=mapper(com.documind.kb.dao.mapper.DocumentImageTaskMapper.class);
        service.process("image-job");assertEquals("pending",jobs.find("image-job").getStatus());assertEquals(1,jobs.find("image-job").getAttempts());
        service.process("image-job");assertEquals(1,jobs.find("image-job").getAttempts());verify(recognition,times(1)).recognize(any());
        jdbc.update("UPDATE t_document_image_task SET available_at=CURRENT_TIMESTAMP-INTERVAL '1 second'");
        service.process("image-job");assertEquals("failed",jobs.find("image-job").getStatus());
        assertEquals("completed",mapper(KnowledgeDocumentMapper.class).selectById("image-doc").getStatus());assertTrue(mapper(KnowledgeDocumentMapper.class).selectById("image-doc").getProcessingErrors().contains("图片"));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk WHERE deleted=0",Integer.class));
        service.process("image-job");verify(recognition,times(2)).recognize(any());
    }
    @Test void oldImageAttemptCannotCallModelsOrPublishOverTheNewDocumentVersion() {
        var recognition=mock(com.documind.kb.multimodal.ImageRecognition.class);var service=imageFixture(recognition);
        jdbc.update("UPDATE t_knowledge_document SET chunk_version=2,chunk_task_id='new-task' WHERE id='image-doc'");
        service.process("image-job");verifyNoInteractions(recognition);
        assertEquals("cancelled",mapper(com.documind.kb.dao.mapper.DocumentImageTaskMapper.class).find("image-job").getStatus());
        assertEquals("running",mapper(KnowledgeDocumentMapper.class).selectById("image-doc").getStatus());
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk WHERE deleted=0",Integer.class));
    }
    @Test void replacedImageLeaseCannotPublishLateModelResults() {
        var recognition=mock(com.documind.kb.multimodal.ImageRecognition.class);var service=imageFixture(recognition);
        when(recognition.recognize(any())).thenAnswer(call->{jdbc.update("UPDATE t_document_image_task SET lease_token='replacement' WHERE id='image-job'");return new com.documind.kb.multimodal.ImageRecognition.Result("OCR","caption",List.of(),java.util.Map.of());});
        service.process("image-job");
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk WHERE deleted=0",Integer.class));
        assertEquals("running",mapper(com.documind.kb.dao.mapper.DocumentImageTaskMapper.class).find("image-job").getStatus());
    }
    private void adaptiveFixture() {
        jdbc.update("INSERT INTO t_knowledge_base(id,name,embedding_model,collection_name,created_by) VALUES ('adaptive-kb','adaptive','model','adaptive','u')");
        jdbc.update("INSERT INTO t_knowledge_document(id,kb_id,doc_name,file_url,file_type,created_by,status,chunk_version,published_parse_version) VALUES ('adaptive-doc','adaptive-kb','Reference Title','source','pdf','u','success',1,1),('other-doc','adaptive-kb','other','source','txt','u','success',1,1)");
    }
    private com.documind.kb.dao.entity.KnowledgeChunkDO adaptiveChunk(String id,String type,String body,String parent,int index) {
        var row=com.documind.kb.dao.entity.KnowledgeChunkDO.builder().id(id).kbId("adaptive-kb").docId("adaptive-doc").content(body).contextHeader("## Context Heading").contentHash(cn.hutool.crypto.SecureUtil.sha256(body)).sourceLocators("[{\"page\":1,\"source_hash\":\"hash\"}]").chunkType(type).chunkIndex(index).parentChunkId(parent).enabled(1).parseVersion(1L).createdBy("u").build();
        row.buildIndexContent("Reference Title");mapper(KnowledgeChunkMapper.class).insert(row);return row;
    }
    @Test void recallAndFeedbackUseInclusiveStartExclusiveEndAndRequireActiveStatus() {
        adaptiveFixture();
        adaptiveChunk("governed", "text", "governance evidence", null, 0);
        var from = OffsetDateTime.parse("2026-12-02T10:00:00Z");
        var to = from.plusHours(1);
        jdbc.update("""
                UPDATE t_knowledge_document SET effective_from=?,effective_to=?,authority_tier=1,version_label='December'
                WHERE id='adaptive-doc'
                """, from, to);
        jdbc.update("""
                INSERT INTO t_retrieval_patch(id,kb_id,kind,identity_key,sample_ref,search_text,status)
                VALUES ('governance-patch','adaptive-kb','question','governance-key','fixture','governance','active')
                """);
        jdbc.update("""
                INSERT INTO t_retrieval_patch_source(patch_id,ordinal,doc_id,chunk_id,parse_version,content_stamp,from_cp,to_cp)
                SELECT 'governance-patch',0,c.doc_id,c.id,c.parse_version,
                       md5(jsonb_build_array(c.content,c.start_offset,c.end_offset,c.source_locators,c.parent_chunk_id)::text),0,10
                FROM t_knowledge_chunk c WHERE c.id='governed'
                """);
        var chunks = mapper(KnowledgeChunkMapper.class);
        var patches = mapper(RetrievalPatchMapper.class);
        for (var outside : List.of(from.minusSeconds(1), to)) {
            assertTrue(chunks.searchKeywords("adaptive", "governance", 10, outside).isEmpty());
            assertTrue(patches.search("adaptive-kb", "governance", List.of("question"), null, 10, outside).isEmpty());
        }
        var hit = chunks.searchKeywords("adaptive", "governance", 10, from).get(0);
        assertEquals(1, hit.authorityTier());
        assertEquals("December", hit.versionLabel());
        assertEquals(1L, hit.publishedParseVersion());
        assertEquals(List.of("governance-patch"),
                patches.validIds("adaptive-kb", List.of("governance-patch"), null, from));
        assertFalse(patches.search("adaptive-kb", "governance", List.of("question"), null, 10, from).isEmpty());

        jdbc.update("UPDATE t_knowledge_document SET lifecycle_status='superseded' WHERE id='adaptive-doc'");
        assertTrue(chunks.eligibleChunks("adaptive", List.of("governed"), from).isEmpty());
        assertTrue(chunks.searchKeywords("adaptive", "governance", 10, from).isEmpty());
        assertTrue(patches.validIds("adaptive-kb", List.of("governance-patch"), null, from).isEmpty());
    }

    @Test void rawParadeDbRanksAreNotVectorConfidence() {
        // This fixture migrates a private schema. Only the production index probe is public-qualified.
        org.junit.jupiter.api.Assumptions.assumeTrue(
                jdbc.queryForObject("SELECT to_regclass('idx_chunk_bm25') IS NOT NULL", Boolean.class));
        adaptiveFixture();
        adaptiveChunk("history", "text", "Redis background", null, 0);
        for (int i = 1; i <= 8; i++)
            adaptiveChunk("other-" + i, "text", "Unrelated material " + i, null, i);
        var chunks = spy(mapper(KnowledgeChunkMapper.class));
        doReturn(true).when(chunks).hasBm25Index();
        var search = new com.documind.kb.service.impl.PgKnowledgeVectorSearchService(
                chunks, new com.documind.repository.vector.config.RagVectorProperties());
        var hit = search.searchKeywords("adaptive", "Redis", 10).get(0);
        assertEquals("history", hit.chunkId());
        assertNull(hit.distance());
        assertTrue(hit.score() > 1, "Expected a raw BM25 rank, got " + hit.score());
        var passage = new EvidenceSnapshot.Passage(new RagEvidence.Vector(hit), null, hit.content());
        assertFalse(EvidenceGap.strongHit(new EvidenceSnapshot(List.of(passage), false)));
    }

    @Test void adaptiveIndexesEnforceAncestorsAndResolveImagesWithoutLosingRecognizedText() {
        adaptiveFixture();adaptiveChunk("big-parent","parent_text","Original parent body",null,0);
        adaptiveChunk("small-text","text","![page](resource://AAAAAAAAAAAAAAAAAAAAAA)","big-parent",0);
        adaptiveChunk("ocr-child","image_ocr","recognized equation 12345","small-text",-1);
        var mapper=mapper(KnowledgeChunkMapper.class);var props=new com.documind.repository.vector.config.RagVectorProperties();var search=new com.documind.kb.service.impl.PgKnowledgeVectorSearchService(mapper,props);
        String vector="[1"+",0".repeat(1023)+"]";
        jdbc.update("INSERT INTO t_knowledge_vector(id,collection_name,content,metadata,embedding) SELECT id,'adaptive',content,'{\"doc_id\":\"adaptive-doc\"}',?::vector FROM t_knowledge_chunk",vector);
        assertEquals(2,mapper.searchVectors("adaptive",vector,10).size()); // Never index/return parent_text.
        var keyword=search.searchKeywords("adaptive","Reference Heading",10);assertEquals(2,keyword.size());assertTrue(keyword.stream().allMatch(h->h.distance()==null && "keyword".equals(h.sourceType())));
        var ocr=new KnowledgeVectorSearchService.Hit("ocr-child", "adaptive-doc", "adaptive-kb", "old snapshot", .1,
                "Reference Title", "pdf", List.of(), "vector", null, List.of("ocr-child"), List.of("ocr-child"),
                2, null, null, null, 1L);
        var expanded=search.expand("adaptive",List.of(ocr));assertEquals(1,expanded.size());assertTrue(expanded.get(0).content().contains("Original parent body"));assertTrue(expanded.get(0).content().contains("recognized equation 12345"));assertTrue(expanded.get(0).contextChunkIds().contains("big-parent"));
        assertTrue(search.expand("wrong-collection",List.of(ocr)).isEmpty());
        adaptiveChunk("chinese","text","苹果种植需要阳光，具有营养价值",null,99);assertTrue(search.searchKeywords("adaptive","种植",10).stream().anyMatch(h->h.chunkId().equals("chinese")));jdbc.update("UPDATE t_knowledge_chunk SET enabled=0 WHERE id='chinese'");
        jdbc.update("UPDATE t_knowledge_chunk SET enabled=0 WHERE id='big-parent'");assertTrue(mapper.searchVectors("adaptive",vector,10).isEmpty());assertTrue(search.searchKeywords("adaptive","Reference",10).isEmpty());assertTrue(search.expand("adaptive",List.of(ocr)).isEmpty());
    }
    @Test void contextualNeighborsAndRelationsUseCurrentBodiesAndCannotCrossDocument() {
        adaptiveFixture();adaptiveChunk("before","text","before context ".repeat(8),null,0);adaptiveChunk("seed","text","edited CURRENT sentence",null,1);adaptiveChunk("after","text","after context ".repeat(8),null,2);adaptiveChunk("remote","text","far page evidence",null,10);
        var hostile=adaptiveChunk("foreign","text","FOREIGN MUST NOT APPEAR",null,0);jdbc.update("UPDATE t_knowledge_chunk SET doc_id='other-doc' WHERE id='foreign'");
        jdbc.update("UPDATE t_knowledge_chunk SET pre_chunk_id='before',next_chunk_id='after',relation_chunks='[\"remote\",\"foreign\"]' WHERE id='seed'");
        var search=new com.documind.kb.service.impl.PgKnowledgeVectorSearchService(mapper(KnowledgeChunkMapper.class),new com.documind.repository.vector.config.RagVectorProperties());
        var seed=new KnowledgeVectorSearchService.Hit("seed", "adaptive-doc", "adaptive-kb", "STALE snapshot with same old offsets", .1,
                "Reference Title", "pdf", List.of(), "vector", null, List.of("seed"), List.of("seed"),
                2, null, null, null, 1L);
        var hit=search.expand("adaptive",List.of(seed)).get(0);assertTrue(hit.content().contains("CURRENT"));assertFalse(hit.content().contains("STALE"));assertTrue(hit.content().contains("before context"));assertTrue(hit.content().contains("after context"));assertTrue(hit.content().contains("far page evidence"));assertFalse(hit.content().contains("FOREIGN"));assertEquals(java.util.Set.of("before","seed","after","remote"),new java.util.HashSet<>(hit.contextChunkIds()));
    }
    private void wirePipeline(Object service,com.documind.kb.service.impl.ChunkEnrichmentProperties props) {
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var policy=new com.documind.kb.ingestion.IngestionPolicy(props,json);
        var registry = mock(com.documind.repository.embedding.EmbeddingModelRegistry.class);
        var client = mock(com.documind.repository.embedding.EmbeddingClient.class);
        var candidate = new com.documind.repository.embedding.config.AiModelProperties.ModelCandidate();
        candidate.setModel("model");
        candidate.setUrl("http://localhost:11434");
        when(client.provider()).thenReturn("ollama");
        when(registry.resolve("model")).thenReturn(
                new com.documind.repository.embedding.EmbeddingModelRegistry.ResolvedModel(candidate, client));
        var values=new java.util.HashMap<String,Object>();values.put("models",registry);values.put("policy",policy);values.put("policies",policy);values.put("storage",new com.documind.kb.ingestion.IndexStorageLedger(dsl));values.put("stages",new com.documind.kb.ingestion.IngestionStages(dsl,json));values.put("dsl",dsl);values.put("transactions",transactions);values.put("vectorProperties",new com.documind.repository.vector.config.RagVectorProperties());
        if (service instanceof com.documind.kb.service.impl.KnowledgeDocumentIndexWriter) {
            var parser = mock(com.documind.doc.parser.DocumentExtractor.class);
            when(parser.normalizeEngine(any())).thenReturn("auto");
            when(parser.normalizeConfig(any())).thenReturn("{}");
            when(parser.cacheIdentity()).thenReturn("test-v1");
            var bases = mapper(KnowledgeBaseMapper.class);
            var extraction = new com.documind.kb.service.impl.KnowledgeDocumentExtractionService(
                    mapper(KnowledgeDocumentMapper.class), bases,
                    mapper(com.documind.kb.dao.mapper.KnowledgeDocumentExtractionMapper.class),
                    mock(FileStorageService.class), parser, json, processor(), catalog(), transactions);
            values.put("fingerprints", new com.documind.kb.service.impl.DocumentConfigFingerprints(extraction,
                    new com.documind.doc.chunk.blockaware.DocumentChunkingService(json), policy, json, bases, registry));
            values.put("events", mock(org.springframework.context.ApplicationEventPublisher.class));
        }
        for(var entry:values.entrySet())if(org.springframework.util.ReflectionUtils.findField(service.getClass(),entry.getKey())!=null)org.springframework.test.util.ReflectionTestUtils.setField(service,entry.getKey(),entry.getValue());
    }
    private void runEnhancements(com.documind.kb.service.impl.DocumentPostprocessingService service, String id) {
        service.run(id);
        for (String child : jdbc.queryForList(
                "SELECT id FROM t_document_enrichment_task WHERE status='pending' ORDER BY kind,id", String.class)) {
            service.runTask(child);
        }
    }
    private com.documind.kb.service.impl.DocumentPostprocessingService postprocessFixture(com.documind.repository.chat.ChatClient chat,com.documind.kb.service.impl.ChunkEnrichmentProperties props) {
        var embedding=mock(com.documind.repository.embedding.ChunkEmbeddingService.class);
        when(embedding.embedChunks(anyList(),anyString(),anyInt())).thenAnswer(call->{java.util.List<com.documind.repository.embedding.ChunkEmbeddingService.ChunkItem> items=call.getArgument(0);return items.stream().map(c->new com.documind.repository.vector.model.VectorChunk(c.chunkId(),c.index(),c.content(),c.metadata(),new float[1024])).toList();});
        var service=new com.documind.kb.service.impl.DocumentPostprocessingService(mapper(com.documind.kb.dao.mapper.DocumentPostprocessMapper.class),mapper(KnowledgeDocumentMapper.class),mapper(KnowledgeBaseMapper.class),mapper(KnowledgeChunkMapper.class),props,chat,embedding,new com.documind.repository.vector.pg.PgVectorStoreService(dsl,new com.fasterxml.jackson.databind.ObjectMapper()),new com.documind.repository.vector.config.RagVectorProperties(),dsl,new com.fasterxml.jackson.databind.ObjectMapper(),transactions);
        wirePipeline(service,props);
        jdbc.update("UPDATE t_knowledge_document SET chunk_task_id='task' WHERE id='adaptive-doc' AND chunk_task_id IS NULL");
        jdbc.update("INSERT INTO t_knowledge_document_chunk_log(id,doc_id,task_version,status,start_time,deadline) SELECT 'task',id,1,'running',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP+interval '1 hour' FROM t_knowledge_document WHERE id='adaptive-doc' AND chunk_task_id='task' ON CONFLICT DO NOTHING");
        return service;
    }
    @Test void postprocessingIndexesSummaryAndQuestionsAndResolvesOriginalEvidence() {
        adaptiveFixture();
        jdbc.update("UPDATE t_knowledge_base SET enrichment_config=?::jsonb WHERE id='adaptive-kb'",
                """
                {"graph":true,"wiki":true,"wikiDebounceSeconds":15}
                """);
        adaptiveChunk("c1", "text", "Alice works with Bob", null, 0);
        adaptiveChunk("c2", "text", "Alice builds engines", null, 10);
        var chat = mock(com.documind.repository.chat.ChatClient.class);
        var call = mock(com.documind.repository.chat.ChatClient.Call.class);
        when(chat.newCall(any())).thenReturn(call);
        doAnswer(inv -> {
            com.documind.repository.chat.ChatClient.DeltaListener listener = inv.getArgument(0);
            listener.onDelta("""
                    {"summary":"Engineering team","items":[
                      {"chunkId":"c1","questions":["Who works with Bob?"]},
                      {"chunkId":"c2","questions":["Who builds engines?"]}
                    ]}
                    """);
            return null;
        }).when(call).execute(any());
        var props = new com.documind.kb.service.impl.ChunkEnrichmentProperties();
        props.setSummary(true);
        props.setQuestions(true);
        props.setModelId("model");
        var service = postprocessFixture(chat, props);
        var doc = mapper(KnowledgeDocumentMapper.class).selectById("adaptive-doc");
        var task = new com.documind.kb.dao.entity.KnowledgeDocumentChunkLogDO();
        task.setId("task");
        task.setTaskVersion(1L);
        service.plan(doc, task);
        service.plan(doc, task);
        var jobs = mapper(com.documind.kb.dao.mapper.DocumentPostprocessMapper.class);
        String id = jobs.due().get(0);
        runEnhancements(service, id);

        assertEquals("success", jdbc.queryForObject(
                "SELECT status FROM t_document_postprocess WHERE id=?", String.class, id));
        assertEquals(3, jdbc.queryForObject(
                "SELECT count(*) FROM t_knowledge_chunk WHERE chunk_type IN ('summary','question')", Integer.class));
        var search = new com.documind.kb.service.impl.PgKnowledgeVectorSearchService(
                mapper(KnowledgeChunkMapper.class), new com.documind.repository.vector.config.RagVectorProperties());
        var summary = search.searchKeywords("adaptive", "Engineering", 10);
        assertEquals(1, summary.size());
        var source = search.expand("adaptive", summary).get(0);
        assertTrue(source.content().contains("Alice builds engines"));
        assertFalse(source.content().contains("Engineering team"));
        assertTrue(source.contextChunkIds().containsAll(List.of("c1", "c2")));
        assertEquals("c1", source.chunkId());
        service.run(id);
        verify(chat, times(2)).newCall(any());
    }
    @Test void staleOrReplacedPostprocessingLeaseCannotPublish() {
        adaptiveFixture();adaptiveChunk("c1","text","evidence",null,0);var chat=mock(com.documind.repository.chat.ChatClient.class);var props=new com.documind.kb.service.impl.ChunkEnrichmentProperties();props.setSummary(true);props.setModelId("model");var service=postprocessFixture(chat,props);var doc=mapper(KnowledgeDocumentMapper.class).selectById("adaptive-doc");var task=new com.documind.kb.dao.entity.KnowledgeDocumentChunkLogDO();task.setId("task");task.setTaskVersion(1L);service.plan(doc,task);String id=mapper(com.documind.kb.dao.mapper.DocumentPostprocessMapper.class).due().get(0);
        jdbc.update("UPDATE t_knowledge_document SET chunk_version=2 WHERE id='adaptive-doc'");service.run(id);verifyNoInteractions(chat);assertEquals("cancelled",jdbc.queryForObject("SELECT status FROM t_document_postprocess WHERE id=?",String.class,id));
        jdbc.update("UPDATE t_knowledge_document SET chunk_version=1 WHERE id='adaptive-doc'");jdbc.update("UPDATE t_document_postprocess SET status='pending',available_at=CURRENT_TIMESTAMP WHERE id=?",id);
        var call=mock(com.documind.repository.chat.ChatClient.Call.class);when(chat.newCall(any())).thenReturn(call);doAnswer(inv->{jdbc.update("UPDATE t_document_enrichment_task SET lease_token='new-owner' WHERE orchestrator_id=? AND kind='summary'",id);((com.documind.repository.chat.ChatClient.DeltaListener)inv.getArgument(0)).onDelta("{\"summary\":\"late answer\"}");return null;}).when(call).execute(any());runEnhancements(service,id);assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk WHERE chunk_type='summary'",Integer.class));
    }

    @Test void summaryUsesOneEightThousandCharacterSampleWithSourceEvidence() {
        adaptiveFixture();adaptiveChunk("c1","text","alpha evidence ".repeat(45),null,0);adaptiveChunk("c2","text","beta evidence ".repeat(45),null,1);
        var chat=mock(com.documind.repository.chat.ChatClient.class);when(chat.newCall(any())).thenAnswer(inv->{com.documind.repository.chat.ChatRequest request=inv.getArgument(0);String summary=request.messages().get(0).content().contains("全局摘要")?"Global complete summary":"Section summary";return new com.documind.repository.chat.ChatClient.Call(){public void execute(com.documind.repository.chat.ChatClient.DeltaListener listener){listener.onDelta("{\"summary\":\""+summary+"\"}");}public void cancel(){}};});
        var props=new com.documind.kb.service.impl.ChunkEnrichmentProperties();props.setSummary(true);props.setModelId("model");props.setMaxInputChars(1000);var service=postprocessFixture(chat,props);var task=new com.documind.kb.dao.entity.KnowledgeDocumentChunkLogDO();task.setId("task");task.setTaskVersion(1L);service.plan(mapper(KnowledgeDocumentMapper.class).selectById("adaptive-doc"),task);String id=mapper(com.documind.kb.dao.mapper.DocumentPostprocessMapper.class).due().get(0);runEnhancements(service,id);
        assertEquals("success",jdbc.queryForObject("SELECT status FROM t_document_postprocess WHERE id=?",String.class,id));assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk WHERE chunk_type='summary'",Integer.class));assertEquals("Section summary",jdbc.queryForObject("SELECT content FROM t_knowledge_chunk WHERE chunk_type='summary'",String.class));assertEquals("[\"c1\", \"c2\"]",jdbc.queryForObject("SELECT evidence_chunk_ids::text FROM t_knowledge_chunk WHERE chunk_type='summary'",String.class));verify(chat,times(1)).newCall(any());
    }

    @Test void adaptiveWorkerPublishesParentsAndChildrenWithJsonDiagnosticsInOneRealTransaction() throws Exception {
        adaptiveFixture();jdbc.update("UPDATE t_knowledge_document SET chunk_config='{\"enableParentChild\":true,\"parentChunkSize\":800,\"childChunkSize\":120}' WHERE id='adaptive-doc'");
        var docs=mapper(KnowledgeDocumentMapper.class);var bases=mapper(KnowledgeBaseMapper.class);var chunks=mapper(KnowledgeChunkMapper.class);var logs=mapper(com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper.class);var tx=new org.springframework.transaction.support.TransactionTemplate(transactions);
        var tasks=new com.documind.kb.service.impl.KnowledgeDocumentTaskService(docs,logs,mapper(com.documind.kb.dao.mapper.KnowledgeDocumentScheduleMapper.class),new com.documind.kb.config.KnowledgeScheduleProperties(),bases,mock(com.documind.kb.schedule.ScheduleStateManager.class),pipelineStages());
        var event=tasks.prepare(docs.selectById("adaptive-doc"),"u");tx.executeWithoutResult(status->tasks.accept(event));
        var json=new com.fasterxml.jackson.databind.ObjectMapper();var model=mock(com.documind.repository.embedding.EmbeddingService.class);when(model.embedBatch(anyList(),anyString())).thenAnswer(call->{List<String> texts=call.getArgument(0);return texts.stream().map(t->{var v=new java.util.ArrayList<Float>(java.util.Collections.nCopies(1024,0f));v.set(0,1f);return (List<Float>)v;}).toList();});
        var embedding=new com.documind.repository.embedding.ChunkEmbeddingService(model);var vectors=new com.documind.repository.vector.pg.PgVectorStoreService(dsl,json);var imageService=mock(com.documind.kb.multimodal.ImageEnrichmentService.class);var writer=new com.documind.kb.service.impl.KnowledgeDocumentIndexWriter(docs,chunks,vectors,tasks,bases,imageService);
        var enrichment=new com.documind.kb.service.impl.ChunkEnrichmentProperties();wirePipeline(writer,enrichment);org.springframework.test.util.ReflectionTestUtils.setField(writer,"embeddings",embedding);org.springframework.test.util.ReflectionTestUtils.setField(writer,"postprocessing",postprocessFixture(mock(com.documind.repository.chat.ChatClient.class),enrichment));
        var publisher=writer;
        String text="# Manual\n\n## First\n"+"原文😀 source sentence。".repeat(100)+"\n## Second\n"+"more evidence。".repeat(100);String hash="a".repeat(64);var extracted=new com.documind.doc.parser.DocumentExtraction(text,"simple",java.util.Map.of("source_sha256",hash),List.of(new com.documind.doc.parser.DocumentExtraction.SourceBlock(0,text.codePointCount(0,text.length()),java.util.Map.of("type","pdf","page",1,"source_hash",hash))),List.of());
        var extraction=mock(com.documind.kb.service.impl.KnowledgeDocumentExtractionService.class);when(extraction.extract(any(),eq(false))).thenReturn(new com.documind.kb.service.impl.KnowledgeDocumentExtractionService.View("prepared",extracted));
        var dependencies=new java.util.HashMap<Class<?>,Object>();dependencies.put(KnowledgeDocumentMapper.class,docs);dependencies.put(KnowledgeBaseMapper.class,bases);dependencies.put(com.documind.kb.service.impl.KnowledgeDocumentTaskService.class,tasks);dependencies.put(com.documind.kb.service.impl.KnowledgeDocumentIndexWriter.class,publisher);dependencies.put(com.documind.kb.service.impl.KnowledgeDocumentExtractionService.class,extraction);dependencies.put(com.documind.doc.chunk.blockaware.DocumentChunkingService.class,new com.documind.doc.chunk.blockaware.DocumentChunkingService(json));dependencies.put(com.fasterxml.jackson.databind.ObjectMapper.class,json);
        var constructor=com.documind.kb.service.impl.KnowledgeDocumentServiceImpl.class.getConstructors()[0];Object[] arguments=java.util.Arrays.stream(constructor.getParameterTypes()).map(type->dependencies.containsKey(type)?dependencies.get(type):mock(type)).toArray();var worker=(com.documind.kb.service.impl.KnowledgeDocumentServiceImpl)constructor.newInstance(arguments);
        assertTrue(worker.executeChunk(event),()->logs.selectById(event.getTaskId()).getErrorMessage());assertEquals("completed",docs.selectById("adaptive-doc").getStatus());assertTrue(docs.selectById("adaptive-doc").getChunkingDiagnostics().contains("childPasses"));assertTrue(logs.selectById(event.getTaskId()).getChunkingDiagnostics().contains("selectedTier"));
        int parentCount=jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk WHERE chunk_type='parent_text' AND deleted=0",Integer.class);int childCount=jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk WHERE chunk_type='text' AND deleted=0",Integer.class);assertTrue(parentCount>0);assertEquals(childCount,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_vector",Integer.class));assertEquals(childCount,docs.selectById("adaptive-doc").getChunkCount());assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk c JOIN t_knowledge_vector v ON c.id=v.id WHERE c.chunk_type='parent_text'",Integer.class));
        for(var row:chunks.listByDocId("adaptive-doc")){assertTrue(row.getIndexContent().startsWith("Reference Title\n"));assertTrue(row.getSourceLocators().contains(hash));assertEquals(row.getContent(),new String(text.codePoints().toArray(),row.getStartOffset(),row.getEndOffset()-row.getStartOffset()));}
    }

    @Test void canonicalTableContextSurvivesStorageAndIndexingWhileManualEditsClearDerivedText() throws Exception {
        adaptiveFixture();String table="| Item | Amount |\n| --- | --- |\n"+"| 苹果😀 | 12345 |\n".repeat(40);String hash="a".repeat(64);var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var extraction=new com.documind.doc.parser.DocumentExtraction(table,"simple",java.util.Map.of(),List.of(new com.documind.doc.parser.DocumentExtraction.SourceBlock(0,table.codePointCount(0,table.length()),java.util.Map.of("type","pdf","page",3,"source_hash",hash))),List.of());
        var split=new com.documind.doc.chunk.blockaware.DocumentChunkingService(json).splitDocument(extraction,com.documind.doc.chunk.blockaware.AdaptiveOptions.from("recursive",java.util.Map.of("chunkSize",120,"overlapSize",20)));var source=new com.documind.doc.parser.SourceIndex(split.document());var mapper=mapper(KnowledgeChunkMapper.class);var rows=new java.util.ArrayList<com.documind.kb.dao.entity.KnowledgeChunkDO>();
        for(var slice:split.slices()){var row=com.documind.kb.dao.entity.KnowledgeChunkDO.builder().id("table-"+rows.size()).kbId("adaptive-kb").docId("adaptive-doc").chunkType("text").chunkIndex(rows.size()).parseVersion(1L).content(slice.content()).contextBody(slice.contextBody()).contextHeader(slice.contextHeader()).startOffset(slice.start()).endOffset(slice.end()).sourceLocators(json.writeValueAsString(source.locators(slice.start(),slice.end()))).contentHash(cn.hutool.crypto.SecureUtil.sha256(slice.content())).enabled(1).createdBy("u").build();row.buildIndexContent("Reference Title");mapper.insert(row);rows.add(row);}
        var continued=rows.stream().filter(r->!r.getContextBody().isEmpty()).findFirst().orElseThrow();var stored=mapper.selectById(continued.getId());assertFalse(stored.getContent().contains("Item"));assertTrue(stored.getContextBody().contains("Item"));assertTrue(stored.getIndexContent().contains("Item"));assertEquals(stored.getContent(),new String(table.codePoints().toArray(),stored.getStartOffset(),stored.getEndOffset()-stored.getStartOffset()));assertFalse(source.locators(stored.getStartOffset(),stored.getEndOffset()).get(0).get("quote").toString().contains("Item"));
        var provider=mock(com.documind.repository.embedding.EmbeddingService.class);when(provider.embedBatch(anyList(),anyString())).thenAnswer(call->{List<String> texts=call.getArgument(0);return texts.stream().map(text->{var v=new java.util.ArrayList<Float>(java.util.Collections.nCopies(1024,0f));v.set(0,1f);return (List<Float>)v;}).toList();});var embedding=new com.documind.repository.embedding.ChunkEmbeddingService(provider);var props=new com.documind.repository.vector.config.RagVectorProperties();var vectors=new com.documind.repository.vector.pg.PgVectorStoreService(dsl,json);
        var items=rows.stream().map(row->new com.documind.repository.embedding.ChunkEmbeddingService.ChunkItem(row.getId(),row.getChunkIndex(),row.getContent(),java.util.Map.of("doc_id","adaptive-doc"),row.embeddingContent())).toList();vectors.indexDocumentChunks("adaptive","adaptive-doc",embedding.embedChunks(items,"model",1024));
        assertEquals(stored.getContent(),jdbc.queryForObject("SELECT content FROM t_knowledge_vector WHERE id=?",String.class,stored.getId()));var search=new com.documind.kb.service.impl.PgKnowledgeVectorSearchService(mapper,props);assertTrue(search.searchKeywords("adaptive","Item",100).stream().anyMatch(hit->hit.chunkId().equals(stored.getId())&&hit.content().contains("Item")));
        var dependencies=new java.util.HashMap<Class<?>,Object>();dependencies.put(KnowledgeChunkMapper.class,mapper);dependencies.put(KnowledgeDocumentMapper.class,mapper(KnowledgeDocumentMapper.class));dependencies.put(KnowledgeBaseMapper.class,mapper(KnowledgeBaseMapper.class));dependencies.put(org.springframework.transaction.PlatformTransactionManager.class,transactions);dependencies.put(com.documind.repository.embedding.ChunkEmbeddingService.class,embedding);dependencies.put(com.documind.repository.vector.config.RagVectorProperties.class,props);dependencies.put(com.documind.repository.vector.VectorStoreService.class,vectors);
        var constructor=com.documind.kb.service.impl.KnowledgeChunkServiceImpl.class.getConstructors()[0];Object[] args=java.util.Arrays.stream(constructor.getParameterTypes()).map(type->dependencies.containsKey(type)?dependencies.get(type):mock(type)).toArray();var service=(com.documind.kb.service.impl.KnowledgeChunkServiceImpl)constructor.newInstance(args);var request=new com.documind.kb.controller.dto.KnowledgeChunkUpdateRequest();request.setContent("Manually edited current content");service.update("adaptive-doc",stored.getId(),request);var edited=mapper.selectById(stored.getId());assertEquals("",edited.getContextBody());assertFalse(edited.getIndexContent().contains("Item"));assertNull(edited.getStartOffset());assertEquals("[]",edited.getSourceLocators());
    }
    private com.documind.kb.service.impl.KnowledgeDocumentIndexWriter pipelineWriter(com.documind.repository.embedding.ChunkEmbeddingService embedding) {
        var docs=mapper(KnowledgeDocumentMapper.class);var logs=mapper(com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper.class);var bases=mapper(KnowledgeBaseMapper.class);
        var tasks=new com.documind.kb.service.impl.KnowledgeDocumentTaskService(docs,logs,mapper(com.documind.kb.dao.mapper.KnowledgeDocumentScheduleMapper.class),new com.documind.kb.config.KnowledgeScheduleProperties(),bases,mock(com.documind.kb.schedule.ScheduleStateManager.class),pipelineStages());
        var writer=new com.documind.kb.service.impl.KnowledgeDocumentIndexWriter(docs,mapper(KnowledgeChunkMapper.class),new com.documind.repository.vector.pg.PgVectorStoreService(dsl,new com.fasterxml.jackson.databind.ObjectMapper()),tasks,bases,mock(com.documind.kb.multimodal.ImageEnrichmentService.class));
        var cfg=new com.documind.kb.service.impl.ChunkEnrichmentProperties();wirePipeline(writer,cfg);org.springframework.test.util.ReflectionTestUtils.setField(writer,"embeddings",embedding);org.springframework.test.util.ReflectionTestUtils.setField(writer,"postprocessing",postprocessFixture(mock(com.documind.repository.chat.ChatClient.class),cfg));jdbc.update("UPDATE t_knowledge_document SET status='running' WHERE id='adaptive-doc'");return writer;
    }
    private void executePipeline(com.documind.kb.service.impl.KnowledgeDocumentIndexWriter writer,List<com.documind.kb.dao.entity.KnowledgeChunkDO> rows){for(var row:rows)jdbc.update("DELETE FROM t_knowledge_chunk WHERE id=?",row.getId());writer.process(mapper(KnowledgeDocumentMapper.class).selectById("adaptive-doc"),mapper(KnowledgeBaseMapper.class).selectById("adaptive-kb"),rows,mapper(com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper.class).selectById("task"),new com.documind.kb.service.impl.KnowledgeDocumentExtractionService.View(null, new com.documind.doc.parser.DocumentExtraction("source","simple",java.util.Map.of(),List.of(),List.of())));}
    @Test void sourceChunksAreDurableBeforeEach200ItemEmbeddingWindowAndParentsAreNeverIndexed(){
        adaptiveFixture();var rows=new java.util.ArrayList<com.documind.kb.dao.entity.KnowledgeChunkDO>();rows.add(adaptiveChunk("large-parent","parent_text","parent source",null,0));for(int i=0;i<401;i++)rows.add(adaptiveChunk("window-"+i,"text","source "+i,"large-parent",i));
        var embedding=mock(com.documind.repository.embedding.ChunkEmbeddingService.class);var sizes=new java.util.ArrayList<Integer>();
        when(embedding.embedChunks(anyList(),anyString(),anyInt())).thenAnswer(call->{List<com.documind.repository.embedding.ChunkEmbeddingService.ChunkItem> items=call.getArgument(0);sizes.add(items.size());assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());assertEquals(402,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk WHERE published=FALSE AND deleted=0",Integer.class));assertTrue(items.stream().noneMatch(c->c.chunkId().equals("large-parent")));assertTrue(items.stream().allMatch(c->c.embeddingText().startsWith("Reference Title\n")));return items.stream().map(c->{float[] v=new float[1024];v[0]=1;return new com.documind.repository.vector.model.VectorChunk(c.chunkId(),c.index(),c.content(),c.metadata(),v);}).toList();});
        jdbc.update("UPDATE t_knowledge_document SET published_parse_version=0 WHERE id='adaptive-doc'");
        executePipeline(pipelineWriter(embedding),rows);assertEquals(List.of(200,200,1),sizes);assertEquals(401,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_vector",Integer.class));assertEquals("completed",mapper(KnowledgeDocumentMapper.class).selectById("adaptive-doc").getStatus());assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM t_document_index_allocation WHERE status='committed'",Integer.class));
    }
    @Test void indexingDisabledStillPersistsAllChunksAndCompletesWithoutCallingAnEmbeddingModel(){
        adaptiveFixture();var row=adaptiveChunk("plain","text","durable content",null,0);jdbc.update("UPDATE t_knowledge_document SET published_parse_version=0 WHERE id='adaptive-doc'");jdbc.update("UPDATE t_knowledge_base SET vector_enabled=FALSE,keyword_enabled=FALSE,embedding_model=NULL WHERE id='adaptive-kb'");var embedding=mock(com.documind.repository.embedding.ChunkEmbeddingService.class);executePipeline(pipelineWriter(embedding),List.of(row));verifyNoInteractions(embedding);assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk WHERE published=TRUE AND deleted=0",Integer.class));assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_vector",Integer.class));assertTrue(mapper(KnowledgeChunkMapper.class).searchKeywords("adaptive","durable",10).isEmpty());assertEquals("completed",mapper(KnowledgeDocumentMapper.class).selectById("adaptive-doc").getStatus());
    }
    @Test
    void aFailedSecondIndexWindowKeepsThePublishedVersionSearchable() {
        adaptiveFixture();
        adaptiveChunk("old", "text", "previous source", null, 0);
        String vector = "[1" + ",0".repeat(1023) + "]";
        jdbc.update("""
                INSERT INTO t_knowledge_vector(id,collection_name,content,metadata,embedding)
                VALUES ('old','adaptive','previous source','{"doc_id":"adaptive-doc"}',?::vector)
                """, vector);
        jdbc.update("""
                INSERT INTO t_document_index_allocation(doc_id,parse_version,owner_key,kb_id,scope_id,bytes,status)
                VALUES ('adaptive-doc',1,'source','adaptive-kb','default',1000,'committed')
                """);
        var rows = new java.util.ArrayList<com.documind.kb.dao.entity.KnowledgeChunkDO>();
        for (int i = 0; i < 201; i++) rows.add(adaptiveChunk("failed-" + i, "text", "source " + i, null, i));

        var chunks = mapper(KnowledgeChunkMapper.class);
        var embedding = mock(com.documind.repository.embedding.ChunkEmbeddingService.class);
        when(embedding.embedChunks(anyList(), anyString(), anyInt())).thenAnswer(call -> {
            List<com.documind.repository.embedding.ChunkEmbeddingService.ChunkItem> items = call.getArgument(0);
            if (items.size() == 1) {
                assertEquals(List.of("old"), chunks.searchVectorsExact("adaptive", vector, 10).stream()
                        .map(KnowledgeChunkMapper.VectorHit::id).toList());
                throw new IllegalStateException("second window offline");
            }
            return items.stream().map(c -> {
                float[] values = new float[1024];
                values[0] = 1;
                return new com.documind.repository.vector.model.VectorChunk(
                        c.chunkId(), c.index(), c.content(), c.metadata(), values);
            }).toList();
        });
        var writer = pipelineWriter(embedding);
        jdbc.update("UPDATE t_knowledge_document SET chunk_version=2 WHERE id='adaptive-doc'");
        jdbc.update("UPDATE t_knowledge_document_chunk_log SET task_version=2 WHERE id='task'");

        assertThrows(IllegalStateException.class, () -> executePipeline(writer, rows));

        assertEquals(1L, mapper(KnowledgeDocumentMapper.class)
                .selectById("adaptive-doc").getPublishedParseVersion());
        assertEquals(List.of("old"), chunks.searchVectors("adaptive", vector, 10).stream()
                .map(KnowledgeChunkMapper.VectorHit::id).toList());
        assertEquals(List.of("old"), jdbc.queryForList("SELECT id FROM t_knowledge_chunk", String.class));
        assertEquals(List.of("old"), jdbc.queryForList("SELECT id FROM t_knowledge_vector", String.class));
        assertEquals(List.of(1L), jdbc.queryForList(
                "SELECT parse_version FROM t_document_index_allocation", Long.class));
    }
    @Test void failedEnhancementsReachTerminalOnceAndDoNotKeepTheDocumentFinalizingForever(){
        adaptiveFixture();adaptiveChunk("evidence","text","Evidence",null,0);var props=new com.documind.kb.service.impl.ChunkEnrichmentProperties();props.setSummary(true);props.setModelId("model");props.setMaxAttempts(1);var chat=mock(com.documind.repository.chat.ChatClient.class);when(chat.newCall(any())).thenThrow(new IllegalStateException("model offline " + "错".repeat(900)));var service=postprocessFixture(chat,props);service.plan(mapper(KnowledgeDocumentMapper.class).selectById("adaptive-doc"),mapper(com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper.class).selectById("task"));runEnhancements(service,mapper(com.documind.kb.dao.mapper.DocumentPostprocessMapper.class).due().get(0));var doc=mapper(KnowledgeDocumentMapper.class).selectById("adaptive-doc");assertEquals("completed",doc.getStatus());assertEquals(0,doc.getPendingSubtasksCount());assertTrue(doc.getProcessingErrors().contains("offline"));String child=jdbc.queryForObject("SELECT id FROM t_document_enrichment_task",String.class);service.runTask(child);assertEquals(0,mapper(KnowledgeDocumentMapper.class).selectById("adaptive-doc").getPendingSubtasksCount());
    }
    @Test void workspaceQuotaSerializesReservationsAndAnExpiredFailureCannotFreeCommittedUsage()throws Exception{
        adaptiveFixture();jdbc.update("UPDATE t_index_storage_scope SET quota_bytes=1000 WHERE id='default'");var ledger=new com.documind.kb.ingestion.IndexStorageLedger(dsl);var kb=mapper(KnowledgeBaseMapper.class).selectById("adaptive-kb");var ready=new java.util.concurrent.CountDownLatch(2);var go=new java.util.concurrent.CountDownLatch(1);var pool=java.util.concurrent.Executors.newFixedThreadPool(2);var accepted=new java.util.concurrent.atomic.AtomicInteger();try{var futures=new java.util.ArrayList<java.util.concurrent.Future<?>>();for(int i=0;i<2;i++){String owner="owner-"+i;futures.add(pool.submit(()->{ready.countDown();try{go.await();new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(tx->{ledger.reserve(kb,"adaptive-doc",1,owner,700);ledger.commit("adaptive-doc",1,owner);});accepted.incrementAndGet();}catch(com.documind.foundation.exceptions.ClientException expected){}catch(InterruptedException error){Thread.currentThread().interrupt();throw new RuntimeException(error);}}));}assertTrue(ready.await(5,java.util.concurrent.TimeUnit.SECONDS));go.countDown();for(var future:futures)future.get(5,java.util.concurrent.TimeUnit.SECONDS);assertEquals(1,accepted.get());ledger.release("adaptive-doc",1,"owner-0");ledger.release("adaptive-doc",1,"owner-1");assertEquals(700,jdbc.queryForObject("SELECT sum(bytes) FROM t_document_index_allocation",Integer.class));}finally{pool.shutdownNow();}
    }
    @Test void parallelSubtasksAndDuplicateDeliveriesDecrementExactlyOnce()throws Exception{
        adaptiveFixture();adaptiveChunk("evidence","text","Alice evidence",null,0);var props=new com.documind.kb.service.impl.ChunkEnrichmentProperties();props.setSummary(true);props.setAutoTag(true);props.setModelId("model");var entered=new java.util.concurrent.CountDownLatch(2);var release=new java.util.concurrent.CountDownLatch(1);var chat=mock(com.documind.repository.chat.ChatClient.class);
        when(chat.newCall(any())).thenAnswer(inv->{com.documind.repository.chat.ChatRequest req=inv.getArgument(0);String output=req.messages().get(0).content().contains("摘要")?"{\"summary\":\"summary\"}":"{\"tags\":[\"engineering\"]}";return new com.documind.repository.chat.ChatClient.Call(){public void execute(com.documind.repository.chat.ChatClient.DeltaListener listener){entered.countDown();try{assertTrue(release.await(5,java.util.concurrent.TimeUnit.SECONDS));}catch(InterruptedException e){throw new RuntimeException(e);}listener.onDelta(output);}public void cancel(){}};});
        var service=postprocessFixture(chat,props);service.plan(mapper(KnowledgeDocumentMapper.class).selectById("adaptive-doc"),mapper(com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper.class).selectById("task"));service.run(mapper(com.documind.kb.dao.mapper.DocumentPostprocessMapper.class).due().get(0));var pool=java.util.concurrent.Executors.newFixedThreadPool(2);try{var futures=jdbc.queryForList("SELECT id FROM t_document_enrichment_task",String.class).stream().map(id->pool.submit(()->service.runTask(id))).toList();assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));assertEquals(2,jdbc.queryForObject("SELECT pending_subtasks_count FROM t_knowledge_document WHERE id='adaptive-doc'",Integer.class));release.countDown();for(var f:futures)f.get(10,java.util.concurrent.TimeUnit.SECONDS);assertEquals("completed",mapper(KnowledgeDocumentMapper.class).selectById("adaptive-doc").getStatus());assertEquals(0,jdbc.queryForObject("SELECT pending_subtasks_count FROM t_knowledge_document WHERE id='adaptive-doc'",Integer.class));for(String id:jdbc.queryForList("SELECT id FROM t_document_enrichment_task",String.class))service.runTask(id);assertEquals(0,jdbc.queryForObject("SELECT pending_subtasks_count FROM t_knowledge_document WHERE id='adaptive-doc'",Integer.class));}finally{release.countDown();pool.shutdownNow();}
    }
    @Test void questionsUseTwentyChunkWindowsAndSkipPureImagePlaceholders(){
        adaptiveFixture();for(int i=0;i<41;i++)adaptiveChunk("q-"+i,"text","evidence "+i,null,i);adaptiveChunk("image","text","![only](resource://AAAAAAAAAAAAAAAAAAAAAA)",null,42);var cfg=new com.documind.kb.service.impl.ChunkEnrichmentProperties();cfg.setQuestions(true);cfg.setModelId("model");var chat=mock(com.documind.repository.chat.ChatClient.class);var service=postprocessFixture(chat,cfg);service.plan(mapper(KnowledgeDocumentMapper.class).selectById("adaptive-doc"),mapper(com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper.class).selectById("task"));service.run(mapper(com.documind.kb.dao.mapper.DocumentPostprocessMapper.class).due().get(0));assertEquals(List.of(1,20,20),jdbc.queryForList("SELECT jsonb_array_length(payload->'chunkIds') FROM t_document_enrichment_task WHERE kind='question' ORDER BY jsonb_array_length(payload->'chunkIds')",Integer.class));assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM t_document_enrichment_task WHERE payload->'chunkIds' ? 'image'",Integer.class));verifyNoInteractions(chat);
    }
    @Test void cancellationStopsInFlightEnhancementPublicationAndClosesItsCounter(){
        adaptiveFixture();adaptiveChunk("evidence","text","source",null,0);var cfg=new com.documind.kb.service.impl.ChunkEnrichmentProperties();cfg.setSummary(true);cfg.setModelId("model");var chat=mock(com.documind.repository.chat.ChatClient.class);var service=postprocessFixture(chat,cfg);var docs=mapper(KnowledgeDocumentMapper.class);var taskService=pipelineTasks();
        var controller=new com.documind.kb.controller.DocumentProcessingController(docs,service,taskService,new com.documind.kb.ingestion.IngestionStages(dsl,new com.fasterxml.jackson.databind.ObjectMapper()),new com.documind.kb.ingestion.IndexStorageLedger(dsl),new com.documind.kb.dao.mapper.DocumentProcessingRepository(dsl));
        var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        when(chat.newCall(any())).thenReturn(new com.documind.repository.chat.ChatClient.Call() {
            public void execute(com.documind.repository.chat.ChatClient.DeltaListener listener) {
                try (var auth = mockStatic(cn.dev33.satoken.stp.StpUtil.class)) {
                    new org.springframework.transaction.support.TransactionTemplate(transactions)
                            .executeWithoutResult(tx -> controller.cancel("adaptive-doc", 1L));
                }
                service.heartbeat();
                listener.onDelta("{\"summary\":\"late answer must not publish\"}");
            }
            public void cancel() { interrupted.set(true); }
        });
        service.plan(docs.selectById("adaptive-doc"),mapper(com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper.class).selectById("task"));runEnhancements(service,mapper(com.documind.kb.dao.mapper.DocumentPostprocessMapper.class).due().get(0));assertEquals("cancelled",docs.selectById("adaptive-doc").getStatus());assertEquals(0,docs.selectById("adaptive-doc").getPendingSubtasksCount());assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk WHERE chunk_type='summary'",Integer.class));assertEquals("cancelled",jdbc.queryForObject("SELECT status FROM t_document_enrichment_task",String.class));
        assertTrue(interrupted.get());
    }

    @Test
    void retiredEnrichmentTasksCompleteTheExistingImportWithoutModelCalls() {
        adaptiveFixture();
        adaptiveChunk("published", "text", "published evidence", null, 0);
        var config = new com.documind.kb.service.impl.ChunkEnrichmentProperties();
        config.setSummary(true);
        config.setQuestions(true);
        config.setModelId("model");
        var chat = mock(com.documind.repository.chat.ChatClient.class);
        var service = postprocessFixture(chat, config);
        var docs = mapper(KnowledgeDocumentMapper.class);
        var log = mapper(com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper.class).selectById("task");
        service.plan(docs.selectById("adaptive-doc"), log);
        service.run(mapper(com.documind.kb.dao.mapper.DocumentPostprocessMapper.class).due().get(0));
        jdbc.update("UPDATE t_document_enrichment_task SET kind='graph' WHERE kind='question'");
        jdbc.update("UPDATE t_document_enrichment_task SET kind='wiki' WHERE kind='summary'");
        jdbc.update("""
                INSERT INTO t_wiki_ingest_op(id,kb_id,doc_id,parse_version)
                SELECT id,kb_id,doc_id,parse_version FROM t_document_enrichment_task WHERE kind='wiki'
                """);

        jdbc.queryForList("SELECT id FROM t_document_enrichment_task", String.class).forEach(service::runTask);

        var document = docs.selectById("adaptive-doc");
        assertEquals("completed", document.getStatus());
        assertEquals(0, document.getPendingSubtasksCount());
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM t_document_enrichment_task WHERE status='cancelled'", Integer.class));
        assertEquals("cancelled", jdbc.queryForObject("SELECT status FROM t_wiki_ingest_op", String.class));
        verifyNoInteractions(chat);
    }

    @Test
    void processingSnapshotUsesCurrentAttemptAndCancellationKeepsPublishedResults() {
        adaptiveFixture();
        adaptiveChunk("published", "text", "published evidence", null, 0);
        var config = new com.documind.kb.service.impl.ChunkEnrichmentProperties();
        config.setSummary(true);
        config.setModelId("model");
        var service = postprocessFixture(mock(com.documind.repository.chat.ChatClient.class), config);
        var docs = mapper(KnowledgeDocumentMapper.class);
        var log = mapper(com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper.class).selectById("task");
        service.plan(docs.selectById("adaptive-doc"), log);
        service.run(mapper(com.documind.kb.dao.mapper.DocumentPostprocessMapper.class).due().get(0));
        jdbc.update("UPDATE t_knowledge_document SET summary='Published summary' WHERE id='adaptive-doc'");
        jdbc.update("INSERT INTO t_knowledge_tag(id,kb_id,name,name_key) VALUES ('tag','adaptive-kb','Topic','topic')");
        jdbc.update("INSERT INTO t_document_tag(doc_id,tag_id,parse_version) VALUES ('adaptive-doc','tag',1)");
        jdbc.update("INSERT INTO t_document_processing_stage(doc_id,parse_version,stage,status) VALUES ('adaptive-doc',0,'extract','failed')");
        jdbc.update("""
                INSERT INTO t_document_image_task
                  (id, doc_id, kb_id, task_id, parse_version, parent_chunk_id, image_ref, image_key,
                   source_type, status, attempts, error_message, create_time)
                VALUES ('current-image','adaptive-doc','adaptive-kb','task',1,'published','current.png','current',
                        'document','failed',3,'OCR unavailable',CURRENT_TIMESTAMP+interval '1 minute'),
                       ('old-image','adaptive-doc','adaptive-kb','task',0,'published','old.png','old',
                        'document','failed',1,'Old failure',CURRENT_TIMESTAMP)
                """);
        var controller = new com.documind.kb.controller.DocumentProcessingController(
                docs, service,
                pipelineTasks(), pipelineStages(), new com.documind.kb.ingestion.IndexStorageLedger(dsl),
                new com.documind.kb.dao.mapper.DocumentProcessingRepository(dsl));
        try (var auth = mockStatic(cn.dev33.satoken.stp.StpUtil.class)) {
            var expected = new com.documind.kb.ingestion.IndexStorageLedger.Usage(4096, 0, 0);
            var quota = new com.documind.kb.controller.DocumentProcessingController.Quota(4096L);
            assertEquals(expected, controller.quota(quota).getData());
            assertEquals(expected, controller.quota().getData());
            var snapshot = controller.processing("adaptive-doc").getData();
            assertEquals("finalizing", snapshot.get("status"));
            assertEquals(1L, snapshot.get("version"));
            assertFalse(snapshot.get("stages").toString().contains("extract"));
            assertTrue(snapshot.get("tasks").toString().contains("count=1"));
            var first = controller.processingTasks("adaptive-doc", 1, 1, 1).getData();
            assertEquals(2, first.getTotal());
            var image = first.getRecords().get(0);
            assertEquals("current-image", image.id());
            assertEquals("image", image.kind());
            assertEquals("failed", image.status());
            assertEquals(3, image.attempts());
            assertEquals("OCR unavailable", image.errorMessage());
            var second = controller.processingTasks("adaptive-doc", 1, 2, 1).getData();
            assertEquals("summary", second.getRecords().get(0).kind());
            assertThrows(com.documind.foundation.exceptions.ClientException.class,
                    () -> controller.cancel("adaptive-doc", 0L));
            new org.springframework.transaction.support.TransactionTemplate(transactions)
                    .executeWithoutResult(tx -> controller.cancel("adaptive-doc", 1L));
            var finalSnapshot = controller.processing("adaptive-doc").getData();
            assertEquals("cancelled", finalSnapshot.get("status"));
            assertEquals("Published summary", finalSnapshot.get("summary"));
            assertTrue(finalSnapshot.get("tags").toString().contains("Topic"));
            assertTrue(finalSnapshot.get("tasks").toString().contains("cancelled"));
            assertEquals("用户取消处理", finalSnapshot.get("errorMessage"));
        }
        pipelineStages().record(log, "embedding", "running", java.util.Map.of(), null);
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM t_document_processing_stage WHERE status='running'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM t_knowledge_chunk WHERE published=TRUE AND deleted=0", Integer.class));
    }

    @Test
    void timedOutFinalizationClosesChildrenStageAndReservations() {
        adaptiveFixture();
        adaptiveChunk("published", "text", "published evidence", null, 0);
        var config = new com.documind.kb.service.impl.ChunkEnrichmentProperties();
        config.setSummary(true);
        config.setQuestions(true);
        config.setModelId("model");
        var service = postprocessFixture(mock(com.documind.repository.chat.ChatClient.class), config);
        service.plan(mapper(KnowledgeDocumentMapper.class).selectById("adaptive-doc"),
                mapper(com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper.class).selectById("task"));
        service.run(mapper(com.documind.kb.dao.mapper.DocumentPostprocessMapper.class).due().get(0));
        jdbc.update("UPDATE t_knowledge_document_chunk_log SET deadline=CURRENT_TIMESTAMP-interval '1 minute' WHERE id='task'");
        jdbc.update("INSERT INTO t_document_index_allocation(doc_id,parse_version,owner_key,kb_id,scope_id,bytes,status) VALUES ('adaptive-doc',1,'child','adaptive-kb','default',10,'reserved')");
        new org.springframework.transaction.support.TransactionTemplate(transactions)
                .executeWithoutResult(tx -> assertEquals(1, pipelineTasks().recoverExpired()));
        var doc = mapper(KnowledgeDocumentMapper.class).selectById("adaptive-doc");
        assertEquals("failed", doc.getStatus());
        assertEquals(0, doc.getPendingSubtasksCount());
        assertEquals("failed", jdbc.queryForObject("SELECT status FROM t_document_processing_stage WHERE stage='postprocess'", String.class));
        assertEquals(List.of("question", "summary"), jdbc.queryForList(
                "SELECT kind FROM t_document_enrichment_task WHERE status='cancelled' ORDER BY kind", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM t_document_index_allocation WHERE status='reserved'", Integer.class));
    }

    @Test
    void togglingAvailabilityDoesNotInvalidatePublishedParseVersion() {
        adaptiveFixture();
        var docs = mapper(KnowledgeDocumentMapper.class);
        var availability = new com.documind.kb.service.impl.KnowledgeDocumentAvailabilityService(
                docs, mapper(KnowledgeBaseMapper.class),
                mock(com.documind.kb.service.impl.KnowledgeDocumentScheduleService.class));
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactions);
        tx.executeWithoutResult(status -> availability.setEnabled("adaptive-doc", false));
        assertEquals(0, docs.selectById("adaptive-doc").getEnabled());
        tx.executeWithoutResult(status -> availability.setEnabled("adaptive-doc", true));
        assertEquals(1L, docs.selectById("adaptive-doc").getChunkVersion());
        jdbc.update("UPDATE t_knowledge_document SET status='finalizing' WHERE id='adaptive-doc'");
        assertThrows(com.documind.foundation.exceptions.ClientException.class,
                () -> tx.executeWithoutResult(status -> availability.setEnabled("adaptive-doc", false)));
        assertEquals(1, docs.selectById("adaptive-doc").getEnabled());
    }

    @Test
    void failedChunkingCanBeRetriedWithoutAcceptingTheOldTaskAgain() {
        jdbc.update("""
                INSERT INTO t_knowledge_base(id,name,embedding_model,collection_name,created_by)
                VALUES ('kb','kb','model','collection','u')
                """);
        jdbc.update("""
                INSERT INTO t_knowledge_document(id,kb_id,doc_name,file_url,file_type,created_by,status,chunk_strategy)
                VALUES ('doc','kb','source.txt','source','txt','u','pending','recursive')
                """);
        var docs = mapper(KnowledgeDocumentMapper.class);
        var tasks = pipelineTasks();
        var tx = new TransactionTemplate(transactions);

        var first = tasks.prepare(docs.selectById("doc"), "u");
        tx.executeWithoutResult(status -> tasks.accept(first));
        assertNotNull(tx.execute(status -> tasks.claim(first)));
        tx.executeWithoutResult(status -> tasks.fail(first, "parse failed"));

        var failed = docs.selectById("doc");
        assertEquals("failed", failed.getStatus());
        var retry = tasks.prepare(failed, "u");
        tx.executeWithoutResult(status -> tasks.accept(retry));
        var accepted = docs.selectById("doc");
        assertEquals("running", accepted.getStatus());
        assertEquals(first.getTaskVersion() + 1, accepted.getChunkVersion());
        assertEquals(retry.getTaskId(), accepted.getChunkTaskId());
        assertNull(tx.execute(status -> tasks.claim(first)));
        assertNotNull(tx.execute(status -> tasks.claim(retry)));
    }

    private com.documind.kb.ingestion.IngestionStages pipelineStages() {
        return new com.documind.kb.ingestion.IngestionStages(dsl,new com.fasterxml.jackson.databind.ObjectMapper());
    }

    private com.documind.kb.service.impl.KnowledgeDocumentTaskService pipelineTasks() {
        return new com.documind.kb.service.impl.KnowledgeDocumentTaskService(
                mapper(KnowledgeDocumentMapper.class),
                mapper(com.documind.kb.dao.mapper.KnowledgeDocumentChunkLogMapper.class),
                mapper(com.documind.kb.dao.mapper.KnowledgeDocumentScheduleMapper.class),
                new com.documind.kb.config.KnowledgeScheduleProperties(),
                mapper(KnowledgeBaseMapper.class), mock(com.documind.kb.schedule.ScheduleStateManager.class),
                pipelineStages());
    }

    @Test
    void nativeEntitySearchUsesScopedLiveChunksAndPreservesSourceCoordinates() {
        adaptiveFixture();
        adaptiveChunk("with-entity", "text", "Project Atlas uses 中文团队", null, 0);
        adaptiveChunk("disabled-entity", "text", "Project Atlas has old notes", null, 1);
        jdbc.update("UPDATE t_knowledge_base SET vector_enabled=FALSE,keyword_enabled=FALSE WHERE id='adaptive-kb'");
        jdbc.update("UPDATE t_knowledge_chunk SET enabled=0 WHERE id='disabled-entity'");
        jdbc.update("""
                INSERT INTO t_chunk_entity(kb_id,doc_id,chunk_id,entity_key) VALUES
                ('adaptive-kb','adaptive-doc','with-entity','project atlas'),
                ('adaptive-kb','adaptive-doc','with-entity','中文团队'),
                ('adaptive-kb','adaptive-doc','disabled-entity','project atlas')
                """);
        var search = new com.documind.kb.service.impl.PgKnowledgeVectorSearchService(
                mapper(KnowledgeChunkMapper.class),
                new com.documind.repository.vector.config.RagVectorProperties());
        var hits = search.searchEntities("adaptive", "询问中文团队和 PROJECT ATLAS", 10);
        assertEquals(List.of("with-entity"), hits.stream()
                .map(com.documind.kb.service.KnowledgeVectorSearchService.Hit::chunkId).toList());
        assertEquals("entity", hits.get(0).sourceType());
        assertFalse(hits.get(0).sourceLocators().isEmpty());
        assertTrue(search.searchEntities("other-space", "Project Atlas", 10).isEmpty());
        assertTrue(search.searchEntities("adaptive", "Project Atlasville", 10).isEmpty());
        jdbc.update("UPDATE t_knowledge_chunk SET content='Changed note' WHERE id='with-entity'");
        assertTrue(search.searchEntities("adaptive", "Project Atlas", 10).isEmpty());
    }

    @Test
    void vectorSearchInSmallWindowFiltersDisabledAndNotYetEffectiveChunks() {
        adaptiveFixture();
        var effectiveFrom = java.time.OffsetDateTime.parse("2026-01-01T00:00:00Z");
        jdbc.update("UPDATE t_knowledge_document SET effective_from=? WHERE id='adaptive-doc'", effectiveFrom);
        // A query without eligibility filtering would fill its candidate window with these closer vectors.
        String closerVec = "[" + String.format("%.4f", 0.99f) + ",0".repeat(1023) + "]";
        for (int i = 0; i < 85; i++) {
            String id = "disabled-" + i;
            var row =
                    com.documind.kb.dao.entity.KnowledgeChunkDO.builder()
                            .id(id)
                            .kbId("adaptive-kb")
                            .docId("adaptive-doc")
                            .content("disabled candidate " + i)
                            .contextHeader("")
                            .contentHash(cn.hutool.crypto.SecureUtil.sha256("disabled-" + i))
                            .chunkType("text")
                            .chunkIndex(i)
                            .enabled(0)
                            .parseVersion(1L)
                            .createdBy("u")
                            .build();
            mapper(KnowledgeChunkMapper.class).insert(row);
            jdbc.update(
                    "INSERT INTO t_knowledge_vector(id,collection_name,content,metadata,embedding)"
                        + " VALUES (?,?,?,'{\"doc_id\":\"adaptive-doc\"}',?::vector)",
                    id,
                    "adaptive",
                    "disabled candidate " + i,
                    closerVec);
        }
        // Further enabled chunks sit outside the top-80 disabled cluster.
        adaptiveChunk("enabled-target-1", "text", "surviving knowledge evidence one", null, 200);
        adaptiveChunk("enabled-target-2", "text", "surviving knowledge evidence two", null, 201);
        String fartherVec = "[0.5,0.5" + ",0".repeat(1022) + "]";
        jdbc.update(
                "INSERT INTO t_knowledge_vector(id,collection_name,content,metadata,embedding)"
                    + " SELECT id,'adaptive',content,'{\"doc_id\":\"adaptive-doc\"}',?::vector FROM t_knowledge_chunk"
                    + " WHERE id IN ('enabled-target-1','enabled-target-2')",
                fartherVec);

        var search =
                new com.documind.kb.service.impl.PgKnowledgeVectorSearchService(
                        mapper(KnowledgeChunkMapper.class),
                        new com.documind.repository.vector.config.RagVectorProperties(),
                        transactions);
        float[] query = new float[1024];
        query[0] = 1.0f;
        assertTrue(search.search("adaptive", query, 2, effectiveFrom.minusSeconds(1)).isEmpty());
        var hits = search.search("adaptive", query, 2, effectiveFrom);
        assertEquals(2, hits.size());
        assertEquals(
                java.util.Set.of("enabled-target-1", "enabled-target-2"),
                hits.stream()
                        .map(com.documind.kb.service.KnowledgeVectorSearchService.Hit::chunkId)
                        .collect(java.util.stream.Collectors.toSet()));
    }

}
