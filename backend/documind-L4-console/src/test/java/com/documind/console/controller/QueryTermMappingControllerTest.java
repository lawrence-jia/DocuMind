package com.documind.console.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.documind.foundation.context.LoginUser;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.MockedStatic;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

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

    @BeforeEach void setup() {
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
        controller = new QueryTermMappingController(jdbc);
        auth = mockStatic(StpUtil.class);
        UserContext.set(LoginUser.builder().username("admin").build());
    }

    @AfterEach void cleanup() {
        UserContext.clear();
        if (auth != null) auth.close();
        if (admin != null) admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    @Test void createListUpdateAndDeleteGlobalRules() {
        var input = new QueryTermMappingController.Payload(" AI ", " 人工智能 ", 1, 10, true, null);
        String id = controller.create(input).getData();
        var page = controller.page(1, 10, "ai").getData();
        assertEquals(1, page.total());
        assertEquals("AI", page.records().get(0).sourceTerm());
        assertEquals("人工智能", page.records().get(0).targetTerm());
        controller.update(id, new QueryTermMappingController.Payload("AI", "智能", 1, 5, false, "测试"));
        assertFalse(controller.page(1, 10, null).getData().records().get(0).enabled());
        controller.delete(id);
        assertEquals(0, controller.page(1, 10, null).getData().total());
        assertThrows(ClientException.class, () -> controller.update(id, input));
        auth.verify(() -> StpUtil.checkRole("admin"), times(7));
    }

    @Test void rejectsUnsafeRulesAndDoesNotExposeDomainSpecificRules() {
        assertThrows(ClientException.class, () -> controller.create(new QueryTermMappingController.Payload("x", "y", 3, 1, true, null)));
        assertThrows(ClientException.class, () -> controller.create(new QueryTermMappingController.Payload(" ", "y", 1, 1, true, null)));
        assertThrows(ClientException.class, () -> controller.create(new QueryTermMappingController.Payload("x", "y", 1, -1, true, null)));
        jdbc.update("INSERT INTO t_query_term_mapping(id,domain,source_term,target_term,match_type,priority,enabled) VALUES ('other','private','x','y',1,1,1)");
        assertEquals(0, controller.page(1, 10, null).getData().total());
        assertThrows(ClientException.class, () -> controller.delete("other"));
    }

    @Test void allOperationsCheckAdminBeforeDatabaseAccess() {
        auth.when(() -> StpUtil.checkRole("admin")).thenThrow(new IllegalStateException("not admin"));
        var payload = new QueryTermMappingController.Payload("x", "y", 1, 1, true, null);
        assertThrows(IllegalStateException.class, () -> controller.page(1, 10, null));
        assertThrows(IllegalStateException.class, () -> controller.create(payload));
        assertThrows(IllegalStateException.class, () -> controller.update("x", payload));
        assertThrows(IllegalStateException.class, () -> controller.delete("x"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM t_query_term_mapping", Integer.class));
    }
}
