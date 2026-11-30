package com.documind.app.migration;

import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class MigrationConfiguration {
    @Bean public org.springframework.boot.autoconfigure.flyway.FlywayConfigurationCustomizer migrationValidation() {
        return config -> config.cleanDisabled(true).baselineOnMigrate(false).ignoreMigrationPatterns(new String[0]);
    }
    @Bean public FlywayMigrationStrategy migrationStrategy() {
        return flyway -> {
            try { DatabaseMigrations.migrate(flyway,false); }
            catch(RuntimeException e) { throw e; }
            catch(Exception e) { throw new IllegalStateException("数据库迁移未完成，请先运行独立迁移工具",e); }
        };
    }
}
