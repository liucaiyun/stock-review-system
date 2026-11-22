package com.yan.stockreview.config;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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
 * 手动执行 Flyway 迁移，并接管所有方言相关的 DDL。
 *
 * <p><b>为什么不用 Spring Boot 自动迁移</b>：Flyway 默认在 Hibernate 建表<b>之前</b>跑，
 * 而 {@code ddl-auto=update} 才是建表的那一方；迁移里若 {@code CREATE INDEX} 引用了还不存在的表会直接失败。
 * 所以关掉自动迁移（{@code spring.flyway.enabled=false}），改由本类在 {@link ApplicationRunner}
 * 阶段（Hibernate 建表之后）执行。
 *
 * <p><b>为什么 DDL 不写在 SQL 脚本里</b>：这套系统要在 H2 和 MySQL 之间切换，
 * 而两边的 DDL 语法不通用：
 * <ul>
 *   <li>{@code CREATE INDEX IF NOT EXISTS} —— MySQL 不支持</li>
 *   <li>{@code ALTER TABLE ... ADD COLUMN IF NOT EXISTS} —— MySQL 不支持</li>
 *   <li>{@code DATEADD('DAY', 1, d)} —— MySQL 要写 {@code DATE_ADD(d, INTERVAL 1 DAY)}</li>
 * </ul>
 * 放在 SQL 里就必须维护两份脚本，迟早走偏。改成 Java 判断「先查元数据，再决定要不要执行」，
 * 一套逻辑同时适用于两种库，且判断依据来自 JDBC 元数据而不是猜测。
 *
 * <p>执行顺序：Flyway 跑纯数据脚本（V2 的 UPDATE 等） → 补索引 → 补列 → 回填。
 * 先后有意义：列要先补上，回填才能成功；索引放最后，写数据更快。
 */
@Configuration
public class FlywayMigrationRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(FlywayMigrationRunner.class);

    /** 索引清单：表、索引名、列、是否唯一。H2/MySQL 共用这一份定义。 */
    private record IndexDef(String table, String name, List<String> columns, boolean unique) {}

    private static final List<IndexDef> INDEXES = List.of(
            new IndexDef("trade_record", "idx_trade_code_date", List.of("code", "trade_date"), false),
            new IndexDef("trade_record", "idx_trade_date", List.of("trade_date"), false),
            new IndexDef("discipline_event", "idx_discipline_code_status", List.of("code", "status"), false),
            new IndexDef("trade_plan", "idx_trade_plan_code_status", List.of("code", "status"), false),
            new IndexDef("sim_order", "idx_sim_order_account_time", List.of("account_id", "trade_date"), false),
            new IndexDef("sim_decision", "idx_sim_dec_account_date", List.of("account_id", "trade_date"), false),
            new IndexDef("sim_candidate", "idx_sim_cand_account_date", List.of("account_id", "pool_date"), false)
    );

    private final DataSource dataSource;
    private final JdbcTemplate jdbcTemplate;

    public FlywayMigrationRunner(DataSource dataSource, JdbcTemplate jdbcTemplate) {
        this.dataSource = dataSource;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        log.info("数据库：{}", DbDialect.describe(dataSource));

        // 1) 纯数据脚本（不涉及方言 DDL）
        runFlyway();

        // 2) 方言相关的 DDL，逐项判断后执行
        try (Connection conn = dataSource.getConnection()) {
            DbDialect.Kind kind = DbDialect.detect(conn);
            ensureIndexes(conn);
            ensureSignalSnapshotColumns(conn, kind);
            ensureWatchCodeUnique(conn);
        } catch (Exception ex) {
            log.warn("执行方言相关 DDL 失败（不影响启动，但索引/约束可能缺失）：{}", ex.getMessage());
        }
    }

    private void runFlyway() {
        try {
            Flyway flyway = Flyway.configure()
                    .dataSource(dataSource)
                    .baselineOnMigrate(true)
                    .baselineVersion("0")
                    .locations("classpath:db/migration")
                    // 允许在脚本内容变更后继续迁移。这里的关键取舍：
                    // V1/V3 原本含 H2 专有语法（CREATE INDEX IF NOT EXISTS、DATEADD），
                    // 不改就没法在 MySQL 上跑；改了已执行过的老库又会 checksum 不匹配。
                    // 折中方案是把这些 DDL 全部移到 Java（DbDialect），脚本退化为空操作，
                    // 再用 repair 让 Flyway 接受新的 checksum。
                    // 安全性：既然脚本已退化为 SELECT 1（无副作用），重写 checksum 不会漏掉任何操作。
                    .ignoreMigrationPatterns("*:missing", "*:future")
                    .load();

            // repair 必须在 migrate 之前：先修正历史表的 checksum，再迁移
            try {
                var repairResult = flyway.repair();
                if (repairResult != null && repairResult.repairActions != null
                        && !repairResult.repairActions.isEmpty()) {
                    log.info("Flyway 历史修正：{}", repairResult.repairActions);
                }
            } catch (Exception ex) {
                log.debug("Flyway repair 跳过：{}", ex.getMessage());
            }

            MigrateResult result = flyway.migrate();
            log.info("Flyway 迁移完成：本次执行 {} 个脚本，当前版本 {}",
                    result.migrationsExecuted, result.targetSchemaVersion);
        } catch (Exception ex) {
            // 迁移失败不阻止启动：DDL 已经由 Java 侧保证，图个索引缺失不该让整个系统打不开
            log.warn("Flyway 迁移失败（不影响启动，索引由 DbDialect 兜底）：{}", ex.getMessage());
        }
    }

    /** 补齐索引。已存在则跳过，所以可以每次启动都跑。 */
    private void ensureIndexes(Connection conn) {
        int created = 0;
        for (IndexDef def : INDEXES) {
            if (!tableExists(conn, def.table())) {
                log.debug("跳过索引 {}：表 {} 不存在", def.name(), def.table());
                continue;
            }
            if (DbDialect.createIndexIfMissing(conn, def.table(), def.name(), def.columns(), def.unique())) {
                created++;
            }
        }
        if (created > 0) {
            log.info("补齐索引 {} 个", created);
        }
    }

    /**
     * signal_snapshot 的两个列 + 回填。
     *
     * <p>对应原来 V3 脚本做的事，改成方言无关的实现：
     * 加列用元数据判断，日期加法按方言生成表达式。
     */
    private void ensureSignalSnapshotColumns(Connection conn, DbDialect.Kind kind) {
        if (!tableExists(conn, "signal_snapshot")) {
            return;
        }
        boolean addedDate = DbDialect.addColumnIfMissing(conn, "signal_snapshot", "capture_date", "DATE");
        boolean addedLag = DbDialect.addColumnIfMissing(conn, "signal_snapshot", "lag_days", "INT");
        if (addedDate || addedLag) {
            log.info("signal_snapshot 补齐列：capture_date={} lag_days={}", addedDate, addedLag);
        }
        // 回填：老行的 capture_date 为空，指向 trade_date 后一天，
        // 让前视偏差过滤器把它们排除（不删数据，仍可追溯）
        try {
            String expr = DbDialect.datePlusDays(kind, "trade_date", 1);
            int filled = jdbcTemplate.update(
                    "UPDATE signal_snapshot SET capture_date = " + expr + " WHERE capture_date IS NULL");
            int lag = jdbcTemplate.update(
                    "UPDATE signal_snapshot SET lag_days = 1 WHERE lag_days IS NULL");
            if (filled > 0 || lag > 0) {
                log.info("signal_snapshot 回填：capture_date {} 行，lag_days {} 行", filled, lag);
            }
        } catch (Exception ex) {
            log.warn("signal_snapshot 回填失败：{}", ex.getMessage());
        }
    }

    /**
     * 自选 code 唯一：防止重复录入把同一只票记两次、导致仓位被双算。
     *
     * <p>有重复数据时降级为普通索引并告警，而不是让启动失败——
     * 用户需要先进页面把重复项清掉，系统不能因此打不开。
     */
    private void ensureWatchCodeUnique(Connection conn) {
        if (!tableExists(conn, "watch_stock")) {
            return;
        }
        boolean ok = DbDialect.createIndexIfMissing(conn, "watch_stock", "uq_watch_code",
                List.of("code"), true);
        if (!ok && !DbDialect.indexExists(conn, "watch_stock", "uq_watch_code")) {
            log.warn("watch_stock(code) 唯一索引创建失败（可能存在重复代码，请先在自选页清理）");
            DbDialect.createIndexIfMissing(conn, "watch_stock", "idx_watch_code", List.of("code"), false);
        }
    }

    /** 表是否存在（避免在 Hibernate 建表前就操作它） */
    private boolean tableExists(Connection conn, String table) {
        for (String t : Arrays.asList(table, table.toUpperCase(), table.toLowerCase())) {
            try (var rs = conn.getMetaData().getTables(conn.getCatalog(), null, t, new String[] {"TABLE"})) {
                if (rs.next()) {
                    return true;
                }
            } catch (Exception ignore) {
                // 换下一个大小写变体
            }
        }
        return false;
    }

    /** 供诊断接口使用：当前配置的索引清单 */
    public List<String> configuredIndexNames() {
        List<String> names = new ArrayList<>();
        for (IndexDef def : INDEXES) {
            names.add(def.table() + "." + def.name());
        }
        return names;
    }
}
