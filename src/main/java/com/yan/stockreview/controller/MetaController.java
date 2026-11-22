package com.yan.stockreview.controller;

import com.yan.stockreview.config.DbDialect;
import com.yan.stockreview.config.FlywayMigrationRunner;
import com.yan.stockreview.service.WatchlistService;
import com.yan.stockreview.strategy.StrategyEngine;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 前后端共享的阈值常量 + 运行时诊断。
 *
 * <p>这些数字原本散落在后端比较和前端文案里（-8%、振幅 8%/实体 2%、RSI 30/70、放量 1.5 倍……），
 * 后端改一处前端文案就开始骗人。统一从这里取，前端只负责展示。
 */
@RestController
@RequestMapping("/api/meta")
public class MetaController {

    private final DataSource dataSource;
    private final JdbcTemplate jdbcTemplate;
    private final Environment environment;
    private final FlywayMigrationRunner migrationRunner;

    public MetaController(DataSource dataSource, JdbcTemplate jdbcTemplate,
                          Environment environment, FlywayMigrationRunner migrationRunner) {
        this.dataSource = dataSource;
        this.jdbcTemplate = jdbcTemplate;
        this.environment = environment;
        this.migrationRunner = migrationRunner;
    }

    @GetMapping("/constants")
    public Map<String, Object> constants() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("divergenceAmpPct", StrategyEngine.DIVERGENCE_AMP_PCT);
        m.put("divergenceBodyPct", StrategyEngine.DIVERGENCE_BODY_PCT);
        m.put("limitUpGapPct", Math.round(StrategyEngine.LIMIT_UP_GAP * 1000) / 10.0);
        m.put("minSamples", StrategyEngine.MIN_SAMPLES);
        m.put("rsiOversold", (int) StrategyEngine.RSI_OVERSOLD);
        m.put("rsiOverbought", (int) StrategyEngine.RSI_OVERBOUGHT);
        m.put("volumeMultiple", StrategyEngine.VOLUME_MULTIPLE);
        m.put("baselineEveryDays", StrategyEngine.BASELINE_EVERY_DAYS);
        m.put("defaultStopPct", WatchlistService.DEFAULT_STOP_PCT);
        m.put("defaultStopPctEtf", WatchlistService.DEFAULT_STOP_PCT_ETF);
        return m;
    }

    /**
     * 数据库诊断：当前连的是哪个库、什么版本、有哪些表、索引齐不齐。
     *
     * <p>为什么需要：切换 profile 后最容易出的事是"以为切了其实没切"——
     * 环境变量没清、命令行参数被后面的覆盖、配置写错文件，都会导致连回旧库。
     * 让人一眼看到实际连上的库和表数量，比翻日志可靠。
     *
     * <p>注意不返回连接串全文和密码：连接串里可能带凭证，只给出脱敏后的主机/库名。
     */
    @GetMapping("/dbinfo")
    public Map<String, Object> dbInfo(@RequestParam(defaultValue = "false") boolean tables) {
        Map<String, Object> m = new LinkedHashMap<>();
        String[] profiles = environment.getActiveProfiles();
        m.put("profiles", profiles.length == 0 ? List.of("default") : List.of(profiles));

        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData md = conn.getMetaData();
            m.put("product", md.getDatabaseProductName());
            m.put("version", md.getDatabaseProductVersion());
            m.put("driver", md.getDriverName());
            m.put("dialect", DbDialect.detect(conn).name());
            m.put("url", maskUrl(md.getURL()));

            // 表清单：用来确认建表是否成功
            List<String> tableNames = jdbcTemplate.queryForList(
                    "SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = "
                            + schemaExpr(conn), String.class);
            m.put("tableCount", tableNames.size());
            if (tables) {
                m.put("tables", tableNames);
            }

            // 关键表的行数：切换库后第一件事就是确认数据有没有过来
            Map<String, Object> counts = new LinkedHashMap<>();
            for (String t : List.of("watch_stock", "trade_record", "sim_account", "sim_position")) {
                counts.put(t, countQuietly(t));
            }
            m.put("rowCounts", counts);

            m.put("configuredIndexes", migrationRunner.configuredIndexNames());
        } catch (Exception ex) {
            m.put("error", ex.getMessage());
        }
        return m;
    }

    private long countQuietly(String table) {
        try {
            Long n = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
            return n == null ? 0 : n;
        } catch (Exception ex) {
            return -1;   // -1 表示表不存在或无权限
        }
    }

    /** 不同库查 information_schema 的 schema 条件不同 */
    private String schemaExpr(Connection conn) {
        return switch (DbDialect.detect(conn)) {
            case MYSQL -> "DATABASE()";
            // H2 默认 schema 是 PUBLIC（大写），但 MODE=MySQL 下可能被转小写，两种都兼容
            default -> "SCHEMA()";
        };
    }

    /** 连接串脱敏：去掉密码、只留主机和库名 */
    private String maskUrl(String url) {
        if (url == null) {
            return null;
        }
        // jdbc:mysql://host:3306/db?params  → jdbc:mysql://host:3306/db
        int q = url.indexOf('?');
        String base = q > 0 ? url.substring(0, q) : url;
        // H2 的 file 路径只保留文件名，避免暴露完整目录结构
        if (base.startsWith("jdbc:h2:file:")) {
            int slash = base.lastIndexOf('/');
            int semi = base.indexOf(';');
            String name = slash >= 0 ? base.substring(slash + 1) : base;
            if (semi >= 0) {
                name = name.substring(0, Math.max(0, name.indexOf(';')));
            }
            return "jdbc:h2:file:***/" + name;
        }
        return base;
    }
}
