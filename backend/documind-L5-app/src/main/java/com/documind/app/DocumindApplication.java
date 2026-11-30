package com.documind.app;

import com.mzt.logapi.starter.annotation.EnableLogRecord;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 应用启动类
 *
 * <p>{@code DocumindApplication} 是 Spring Boot 的入口类，也是所有 Bean 的「装配中心」。
 * 通过 {@code mvn spring-boot:run} 或直接运行 {@code main} 方法即可启动整个后端服务。
 */
@EnableLogRecord(tenant = "documind", proxyTargetClass = true)
@EnableScheduling
@MapperScan(basePackages = {
        "com.documind.identity.dao.mapper",
        "com.documind.kb.dao.mapper",
        "com.documind.rag.dao.mapper",
        "com.documind.rag.trace",
        "com.documind.rag.attachment",
        "com.documind.repository.resource",
        "com.documind.repository.audit.dao.mapper",
        "com.documind.console.sample.dao.mapper",
        "com.documind.console.dao.mapper"
})
@SpringBootApplication(scanBasePackages = "com.documind")
public class DocumindApplication {

    public static void main(String[] args) {
        // 启动 Spring Boot 应用：自动完成内嵌 Tomcat 启动、Bean 装配、配置加载等
        SpringApplication.run(DocumindApplication.class, args);
    }
}
