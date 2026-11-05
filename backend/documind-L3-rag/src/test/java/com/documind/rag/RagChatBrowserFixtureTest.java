package com.documind.rag;

import com.documind.foundation.context.*;
import com.documind.foundation.dto.*;
import com.documind.foundation.exceptions.GlobalExceptionHandler;
import com.documind.kb.service.*;
import com.documind.rag.config.*;
import com.documind.rag.controller.*;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.*;
import com.documind.rag.service.*;
import com.documind.repository.chat.*;
import com.documind.repository.embedding.config.AiModelProperties;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.*;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.*;
import org.springframework.boot.web.servlet.server.ServletWebServerFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.*;
import java.io.IOException;
import java.net.InetAddress;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "DOCUMIND_BROWSER_FIXTURE", matches = "true")
class RagChatBrowserFixtureTest {
    static RagPersistenceIntegrationTest database;

    @Test void serveIsolatedApplicationForBrowserVerification() throws Exception {
        database = new RagPersistenceIntegrationTest();
        database.setup();
        database.resetDatabase();
        ConfigurableApplicationContext context = null;
        try {
            var app = new SpringApplication(FixtureConfiguration.class);
            app.setWebApplicationType(WebApplicationType.SERVLET);
            app.setDefaultProperties(Map.of("spring.config.name", "rag-browser-fixture-only", "spring.main.banner-mode", "off",
                    "spring.servlet.multipart.max-file-size", "50MB", "spring.servlet.multipart.max-request-size", "100MB"));
            context = app.run();
            new CountDownLatch(1).await(45, TimeUnit.MINUTES);
        } finally {
            if (context != null) context.close();
            else database.cleanup();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({RagChatController.class, ConversationController.class, RagChatService.class,
            RagExecutionConfiguration.class, FixtureEndpoints.class, GlobalExceptionHandler.class})
    static class FixtureConfiguration implements WebMvcConfigurer {
        @Bean(destroyMethod = "cleanup") RagPersistenceIntegrationTest fixtureDatabase() { return database; }
        @Bean ChatTaskService tasks(RagPersistenceIntegrationTest fixture, RagChatProperties properties) {
            return fixture.proxy(new ChatTaskService(fixture.conversationMapper, fixture.messageMapper, fixture.taskMapper,
                    fixture.catalog, properties, fixture.json, fixture.validators.getValidator(), fixture.transactions));
        }
        @Bean ConversationService conversations(RagPersistenceIntegrationTest fixture) { return fixture.conversations; }
        @Bean LocalValidatorFactoryBean validator() { return new LocalValidatorFactoryBean(); }
        @Bean RagChatProperties chatProperties() {
            var properties = new RagChatProperties();
            properties.setTaskTimeoutSeconds(30);
            properties.setQueryRewriteEnabled(false);
            return properties;
        }
        @Bean AiModelProperties modelProperties() {
            var properties = new AiModelProperties();
            properties.getChat().setDefaultModel("isolated-browser-model");
            return properties;
        }
        @Bean KnowledgeBaseCatalog catalog(RagPersistenceIntegrationTest fixture) {
            when(fixture.catalog.listReady()).thenReturn(List.of(scope()));
            return fixture.catalog;
        }
        @Bean RagRetrievalService retrieval() {
            var service = mock(RagRetrievalService.class);
            when(service.retrieve(anyString(), anyString())).thenAnswer(call -> {
                String question = call.getArgument(1);
                if (question.contains("无依据")) return new RagRetrievalResult(scope(), List.of());
                return new RagRetrievalResult(scope(), List.of(
                        new KnowledgeVectorSearchService.Hit("preview-chunk", "preview-document", "preview-kb",
                                "事务的原子性要求一组数据库操作要么全部提交，要么全部回滚。", 0.1, "数据库事务指南.pdf", "pdf"),
                        new KnowledgeVectorSearchService.Hit("preview-chunk-2", "preview-document", "preview-kb",
                                "事务失败时需要回滚，避免只完成部分写入。", 0.12, "数据库事务指南.pdf", "pdf"),
                        new KnowledgeVectorSearchService.Hit("preview-chunk-3", "preview-document-2", "preview-kb",
                                "隔离性用于控制并发事务彼此可见的变化。", 0.15, "事务隔离说明.md", "md")));
            });
            return service;
        }
        @Bean com.documind.rag.history.RagHistoryStore history() { return new com.documind.rag.history.RagHistoryStore(database.jdbc, database.transactions); }
        @Bean QueryTermNormalizer terms() { return new QueryTermNormalizer(database.jdbc); }
        @Bean QueryRewriteService rewrite(RagChatProperties properties) { return new QueryRewriteService(properties, database.json); }
        @Bean com.fasterxml.jackson.databind.ObjectMapper json() { return database.json; }
        @Bean RagPromptBuilder prompts(RagChatProperties properties) { return new RagPromptBuilder(properties, database.json); }
        @Bean ChatClient model() {
            return request -> new ChatClient.Call() {
                final AtomicBoolean cancelled = new AtomicBoolean();
                volatile Thread reader;
                @Override public void execute(ChatClient.DeltaListener listener) {
                    reader = Thread.currentThread();
                    try {
                        String question = request.messages().get(request.messages().size() - 1).content();
                        if (question.contains("首段延迟")) Thread.sleep(15_000);
                        for (String text : List.of("根据知识库资料，", "事务的原子性", "意味着一组操作", "要么全部成功，", "要么全部回滚。", "[来源1]", "失败时需要回滚。", "[来源2]", "隔离性控制并发事务的可见性。", "[来源3]")) {
                            if (cancelled.get()) throw new CancellationException();
                            listener.onDelta(text);
                            if (question.contains("测试失败")) throw new IllegalStateException("controlled model failure");
                            Thread.sleep(question.contains("慢速") ? 1000 : 200);
                        }
                    } catch (InterruptedException interrupted) {
                        throw new CancellationException();
                    } finally { reader = null; }
                }
                @Override public void cancel() {
                    cancelled.set(true);
                    var active = reader;
                    if (active != null) active.interrupt();
                }
            };
        }
        @Bean ServletWebServerFactory webServer() throws Exception {
            var factory = new TomcatServletWebServerFactory(9091);
            factory.setAddress(InetAddress.getByName("127.0.0.1"));
            factory.setContextPath("/api/documind");
            return factory;
        }
        @Bean DispatcherServlet dispatcherServlet() { return new DispatcherServlet(); }
        @Bean ServletRegistrationBean<DispatcherServlet> dispatcherRegistration(DispatcherServlet dispatcher) {
            return new ServletRegistrationBean<>(dispatcher, "/");
        }
        @Bean FilterRegistrationBean<OncePerRequestFilter> identity() {
            var filter = new OncePerRequestFilter() {
                @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                                          FilterChain chain) throws ServletException, IOException {
                    if ("OPTIONS".equals(request.getMethod()) || request.getRequestURI().endsWith("/auth/login")
                            || request.getRequestURI().endsWith("/fixture/health")) {
                        chain.doFilter(request, response);
                        return;
                    }
                    if (!"browser-fixture-token".equals(request.getHeader("Authorization"))) {
                        response.setStatus(401);
                        response.setContentType("application/json");
                        response.getWriter().write("{\"code\":\"A000001\",\"message\":\"未登录\"}");
                        return;
                    }
                    UserContext.set(LoginUser.builder().userId("browser-user").username("preview").role("user").build());
                    try { chain.doFilter(request, response); }
                    finally { UserContext.clear(); }
                }
            };
            var registration = new FilterRegistrationBean<OncePerRequestFilter>(filter);
            registration.setAsyncSupported(true);
            return registration;
        }
        @Override public void addCorsMappings(CorsRegistry registry) {
            registry.addMapping("/**").allowedOrigins("http://localhost:5174", "http://127.0.0.1:5174")
                    .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                    .allowedHeaders("Authorization", "Content-Type");
        }
    }

    static KnowledgeBaseCatalog.Scope scope() {
        return new KnowledgeBaseCatalog.Scope("preview-kb", "浏览器验收知识库（隔离数据）", "preview-space", "preview-embedding");
    }

    @RestController
    static class FixtureEndpoints {
        @PostMapping("/auth/login") Result<Map<String, String>> login() {
            return Results.success(Map.of("userId", "browser-user", "username", "preview", "role", "user", "token", "browser-fixture-token"));
        }
        @GetMapping("/user/me") Result<Map<String, String>> me() {
            return Results.success(Map.of("userId", "browser-user", "username", "preview", "role", "user"));
        }
        @PostMapping("/auth/logout") Result<Void> logout() { return Results.success(); }
        @GetMapping("/fixture/health") Result<String> health() { return Results.success("isolated RAG fixture"); }
    }
}
