package com.documind.foundation.config;

import org.jooq.SQLDialect;
import org.jooq.conf.Settings;
import org.springframework.boot.autoconfigure.jooq.DefaultConfigurationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * jOOQ 全局配置：固定 PostgreSQL 方言、关闭默认 schema 限定以适配多 schema/search_path，并关闭启动 Logo/Tip 输出。
 */
@Configuration
public class JooqConfig {

    static {
        System.setProperty("org.jooq.no-logo", "true");
        System.setProperty("org.jooq.no-tips", "true");
    }

    @Bean
    public DefaultConfigurationCustomizer jooqConfigurationCustomizer() {
        return configuration -> configuration
                .set(SQLDialect.POSTGRES)
                .set(new Settings().withRenderSchema(false));
    }
}
