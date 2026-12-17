package com.documind.rag.controller;

import com.documind.rag.TestIds;
import cn.dev33.satoken.stp.StpUtil;
import com.documind.rag.service.QueryTermMappingService;
import com.documind.rag.service.QueryTermMappingService.Payload;
import com.documind.rag.dao.mapper.QueryTermMappingMapper;
import com.documind.rag.service.QueryTermNormalizer;
import com.documind.foundation.constants.BizChangeLogContext;
import com.documind.foundation.context.LoginUser;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import org.jooq.SQLDialect;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.MockedStatic;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.aop.framework.ProxyFactory;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "DOCUMIND_TEST_JDBC_URL", matches = ".+")
class QueryTermMappingControllerTest {
    private final String schema = "mapping_" + UUID.randomUUID().toString().replace("-", "");
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private QueryTermMappingController controller;
    private MockedStatic<StpUtil> auth;
    private BizChangeLogContext audit;
    private QueryTermNormalizer normalizer;

    @BeforeEach void setup() throws Exception {
        String url = System.getenv("DOCUMIND_TEST_JDBC_URL");
        String user = System.getenv().getOrDefault("DOCUMIND_TEST_DB_USER", "postgres");
        String password = System.getenv().getOrDefault("DOCUMIND_TEST_DB_PASSWORD", "postgres");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        admin.execute("CREATE SCHEMA " + schema);
        jdbc = new JdbcTemplate(new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema + ",public", user, password));
        jdbc.execute("""
                CREATE TABLE t_query_term_mapping (
                  id varchar(20) PRIMARY KEY, domain varchar(64), source_term varchar(128) NOT NULL,
                  target_term varchar(128) NOT NULL, match_type smallint NOT NULL, priority integer NOT NULL,
                  enabled smallint NOT NULL, remark varchar(255), create_by varchar(20), update_by varchar(20),
                  create_time timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP, update_time timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  deleted smallint NOT NULL DEFAULT 0)
                """);
        var mapper = new QueryTermMappingMapper(DSL.using(
                new TransactionAwareDataSourceProxy(jdbc.getDataSource()),
                SQLDialect.POSTGRES,
                new Settings().withRenderSchema(false)));
        audit = mock(BizChangeLogContext.class);
        var proxy = new ProxyFactory(new QueryTermMappingService(TestIds.create(), mapper, audit));
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(jdbc.getDataSource()),
                new AnnotationTransactionAttributeSource()));
        controller = new QueryTermMappingController((QueryTermMappingService) proxy.getProxy());
        normalizer = new QueryTermNormalizer(mapper);
        auth = mockStatic(StpUtil.class);
        UserContext.set(LoginUser.builder().username("admin").build());
    }

    @AfterEach void cleanup() {
        UserContext.clear();
        if (auth != null) auth.close();
        if (admin != null) admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    @Test void createListUpdateAndDeleteGlobalRules() {
        var input = new Payload(" AI ", " 人工智能 ", 1, 10, true, null);
        String id = controller.create(input).getData();
        var page = controller.page(1, 10, "ai").getData();
        assertEquals(1, page.total());
        assertEquals("AI", page.records().get(0).sourceTerm());
        assertEquals("人工智能", page.records().get(0).targetTerm());
        assertEquals("人工智能", normalizer.normalize("AI"));
        assertEquals(0, controller.page(1, 10, "%").getData().total());
        controller.update(id, new Payload("AI", "智能", 1, 5, false, "测试"));
        assertFalse(controller.page(1, 10, null).getData().records().get(0).enabled());
        assertEquals("AI", normalizer.normalize("AI"));
        controller.delete(id);
        assertEquals(0, controller.page(1, 10, null).getData().total());
        assertThrows(ClientException.class, () -> controller.update(id, input));
        auth.verify(() -> StpUtil.checkRole("admin"), times(8));
    }

    @Test void rejectsUnsafeRulesAndDoesNotExposeDomainSpecificRules() {
        assertThrows(ClientException.class, () -> controller.create(new Payload("x", "y", 3, 1, true, null)));
        assertThrows(ClientException.class, () -> controller.create(new Payload(" ", "y", 1, 1, true, null)));
        assertThrows(ClientException.class, () -> controller.create(new Payload("x", "y", 1, -1, true, null)));
        jdbc.update("INSERT INTO t_query_term_mapping(id,domain,source_term,target_term,match_type,priority,enabled) VALUES ('other','private','x','y',1,1,1)");
        assertEquals(0, controller.page(1, 10, null).getData().total());
        assertThrows(ClientException.class, () -> controller.delete("other"));
    }

    @Test void rollsBackUpdateWhenSnapshotCannotBePrepared() {
        var original = new Payload("old", "value", 1, 1, true, null);
        String id = controller.create(original).getData();
        doThrow(new IllegalStateException("audit snapshot failed")).when(audit).put(eq(id), anyList(), any());
        assertThrows(IllegalStateException.class,
                () -> controller.update(id, new Payload("new", "value", 1, 1, true, null)));
        assertEquals("old", controller.page(1, 10, null).getData().records().get(0).sourceTerm());
    }

    @Test void allOperationsCheckAdminBeforeDatabaseAccess() {
        auth.when(() -> StpUtil.checkRole("admin")).thenThrow(new IllegalStateException("not admin"));
        var payload = new Payload("x", "y", 1, 1, true, null);
        assertThrows(IllegalStateException.class, () -> controller.page(1, 10, null));
        assertThrows(IllegalStateException.class, () -> controller.create(payload));
        assertThrows(IllegalStateException.class, () -> controller.update("x", payload));
        assertThrows(IllegalStateException.class, () -> controller.delete("x"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM t_query_term_mapping", Integer.class));
    }
}
