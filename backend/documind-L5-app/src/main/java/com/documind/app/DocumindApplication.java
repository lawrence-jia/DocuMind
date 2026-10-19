package com.documind.app;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 应用启动类
 *
 * <p>{@code DocumindApplication} 是 Spring Boot 的入口类，也是所有 Bean 的「装配中心」。
 * 通过 {@code mvn spring-boot:run} 或直接运行 {@code main} 方法即可启动整个后端服务。
 */
@MapperScan(basePackages = {
        // 扫描 Mapper 接口所在包，让 MyBatis 为这些接口生成动态代理实现并注册为 Bean。
        // 登录与用户管理用到的 UserMapper（identity 模块）就位于该包下。
        "com.documind.identity.dao.mapper"
})
@SpringBootApplication(scanBasePackages = "com.documind")
public class DocumindApplication {

    public static void main(String[] args) {
        // 启动 Spring Boot 应用：自动完成内嵌 Tomcat 启动、Bean 装配、配置加载等
        SpringApplication.run(DocumindApplication.class, args);
    }
}
