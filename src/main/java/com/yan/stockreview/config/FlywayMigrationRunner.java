package com.yan.stockreview.config;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 手动执行 Flyway 迁移。
 *
 * <p>为什么不用 Spring Boot 自动迁移：Flyway 默认在 Hibernate 建表<b>之前</b>跑，而
 * {@code ddl-auto=update} 是把表建出来的那一方；迁移里若 {@code CREATE INDEX} 引用了还不存在的表会直接失败。
 * 所以关掉自动迁移（{@code spring.flyway.enabled=false}），改由本类在 {@link ApplicationRunner}
 * 阶段（Hibernate 建表之后）执行，既能给老库补索引/约束，也能在全新库上正常工作。
 *
 * <p>{@code baselineOnMigrate=true}：老库没有 flyway 历史表时，先把现状标记为版本 0，再往后迁移。
 * 迁移失败只告警、不影响启动。
 */
@Configuration
public class FlywayMigrationRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(FlywayMigrationRunner.class);

    private final DataSource dataSource;
    private final JdbcTemplate jdbcTemplate;

    public FlywayMigrationRunner(DataSource dataSource, JdbcTemplate jdbcTemplate) {
        this.dataSource = dataSource;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            Flyway flyway = Flyway.configure()
                    .dataSource(dataSource)
                    .baselineOnMigrate(true)
                    .baselineVersion("0")
                    .locations("classpath:db/migration")
                    .load();
            MigrateResult result = flyway.migrate();
            log.info("Flyway 迁移完成：本次执行 {} 个脚本，当前版本 {}",
                    result.migrationsExecuted, result.targetSchemaVersion);
        } catch (Exception ex) {
            log.warn("Flyway 迁移失败（不影响启动，索引/约束可能缺失）：{}", ex.getMessage());
        }
        applyWatchCodeUnique();
    }

    /** 自选 code 唯一：防止重复录入把同一只票记两次、导致仓位被双算。有重复时降级为普通索引并告警。 */
    private void applyWatchCodeUnique() {
        try {
            jdbcTemplate.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_watch_code ON watch_stock (code)");
        } catch (Exception ex) {
            log.warn("watch_stock(code) 唯一索引创建失败（可能存在重复代码，请先在自选页清理）：{}", ex.getMessage());
            try {
                jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_watch_code ON watch_stock (code)");
            } catch (Exception ex2) {
                log.warn("watch_stock(code) 普通索引也创建失败：{}", ex2.getMessage());
            }
        }
    }
}
