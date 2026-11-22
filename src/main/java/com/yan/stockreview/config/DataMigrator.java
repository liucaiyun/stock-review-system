package com.yan.stockreview.config;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * H2 → MySQL 数据搬迁。
 *
 * <p><b>为什么需要它</b>：切换数据库最容易出的事不是"连不上"，而是"连上了但是空的"。
 * 这套系统里存着真实持仓、成交流水、模拟盘账户和历史复盘，
 * 如果只是改配置指向 MySQL，用户会看到一个全新空库，以为数据丢了。
 * 所以提供一键搬迁，读 H2 写完 MySQL，而不是让人手动导 SQL（手导必然漏表、漏自增）。
 *
 * <p><b>做法</b>：不生成 SQL 文件，直接 JDBC 两边对拷——
 * 这样能自动处理转义、编码、类型转换，也不会因为某个字符串里有单引号就整条失败。
 *
 * <p><b>幂等</b>：默认先清空目标表再写（{@code truncate=true}），可以反复跑；
 * 想追加则传 {@code truncate=false}，但那样重复跑会产生重复数据，只适合首次导入。
 *
 * <p><b>哪些表迁、哪些不迁</b>：
 * <ul>
 *   <li>业务表全迁（自选、成交、计划、纪律事件、净值、复盘、模拟盘全套）</li>
 *   <li>{@code flyway_schema_history} 不迁——那是迁移元数据，目标库要自己重新建立</li>
 *   <li>{@code kline_bar} 可选：它是历史行情缓存，可重新拉取，且通常几十万行。
 *       默认<b>不迁</b>（{@code includeKline=false}），需要时显式开启。</li>
 * </ul>
 *
 * <p>本类<b>不使用注入的 DataSource</b>：迁移需要同时连两个库，
 * 且要能在独立进程（命令行工具）里跑，所以连接完全由方法参数决定。
 * 作为 Spring Bean 存在只是为了将来能做管理接口，构造参数不参与实际使用。
 */
@Service
public class DataMigrator {

    private static final Logger log = LoggerFactory.getLogger(DataMigrator.class);

    /**
     * 迁移顺序：被引用的表先迁。
     *
     * <p>这套系统没用数据库外键约束（全靠应用层保证），所以顺序不是硬要求，
     * 但按依赖顺序写仍然更好读，将来加外键也不用改这里。
     */
    private static final List<String> BUSINESS_TABLES = List.of(
            "watch_stock",
            "trade_record",
            "trade_plan",
            "discipline_event",
            "equity_snapshot",
            "daily_review",
            "review_item",
            "signal_snapshot",
            "sim_account",
            "sim_position",
            "sim_order",
            "sim_decision",
            "sim_candidate",
            "sim_report"
    );

    /** 历史行情缓存，量大且可重新拉，默认不迁 */
    private static final String KLINE_TABLE = "kline_bar";

    private final DataSource dataSource;

    public DataMigrator(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** 迁移结果 */
    public record TableResult(String table, long sourceRows, long copiedRows, String error) {
        public boolean ok() {
            return error == null;
        }
    }

    public record MigrateReport(
            String sourceInfo,
            String targetInfo,
            List<TableResult> tables,
            long totalRows,
            long elapsedMs,
            String error
    ) {
        public boolean ok() {
            return error == null;
        }
    }

    /**
     * 从 H2 迁移到 MySQL（源库用默认 sa 账号）。
     *
     * @param h2Path       H2 库文件路径（不含 .mv.db 后缀），如 {@code E:/WorkBuddy/stock-review-system/data/stock-review}
     * @param mysqlUrl     目标 JDBC URL（含库名）
     * @param mysqlUser    MySQL 用户名
     * @param mysqlPass    MySQL 密码
     * @param truncate     是否先清空目标表（true=可重复执行）
     * @param includeKline 是否迁移历史 K 线
     */
    public MigrateReport h2ToMysql(String h2Path, String mysqlUrl, String mysqlUser, String mysqlPass,
                                   boolean truncate, boolean includeKline) {
        return h2ToMysql(h2Path, "sa", "", mysqlUrl, mysqlUser, mysqlPass, truncate, includeKline);
    }

    /**
     * 从 H2 迁移到 MySQL（源库账号可指定）。
     *
     * @param h2User H2 用户名，空则用 sa
     * @param h2Pass H2 密码，空则用空密码
     */
    public MigrateReport h2ToMysql(String h2Path, String h2User, String h2Pass,
                                   String mysqlUrl, String mysqlUser, String mysqlPass,
                                   boolean truncate, boolean includeKline) {
        long start = System.currentTimeMillis();
        List<TableResult> results = new ArrayList<>();
        List<String> tables = new ArrayList<>(BUSINESS_TABLES);
        if (includeKline) {
            tables.add(KLINE_TABLE);
        }

        String sourceInfo;
        String targetInfo;
        String fatal = null;
        long total = 0;

        try (Connection src = openH2(h2Path, h2User, h2Pass);
             Connection dst = openMysql(mysqlUrl, mysqlUser, mysqlPass)) {

            sourceInfo = describe(src);
            targetInfo = describe(dst);

            // 校验：目标必须是 MySQL，源必须是 H2。搞反了会直接毁掉数据。
            if (DbDialect.detect(src) != DbDialect.Kind.H2) {
                return new MigrateReport(sourceInfo, targetInfo, results, 0,
                        System.currentTimeMillis() - start, "源库不是 H2，已中止（防止搞反方向）");
            }
            if (DbDialect.detect(dst) != DbDialect.Kind.MYSQL) {
                return new MigrateReport(sourceInfo, targetInfo, results, 0,
                        System.currentTimeMillis() - start, "目标库不是 MySQL，已中止");
            }

            dst.setAutoCommit(false);
            for (String table : tables) {
                TableResult r = copyTable(src, dst, table, truncate);
                results.add(r);
                if (r.ok()) {
                    total += r.copiedRows();
                }
                log.info("迁移 {}：源 {} 行 → 目标 {} 行{}",
                        table, r.sourceRows(), r.copiedRows(),
                        r.ok() ? "" : "（失败：" + r.error() + "）");
            }
            dst.commit();
            dst.setAutoCommit(true);
        } catch (Exception ex) {
            fatal = ex.getMessage();
            log.warn("迁移中断：{}", ex.getMessage());
            return new MigrateReport("H2:" + h2Path, mysqlUrl, results, total,
                    System.currentTimeMillis() - start, fatal);
        }

        return new MigrateReport(sourceInfo, targetInfo, results, total,
                System.currentTimeMillis() - start, null);
    }

    /** 只统计两边各表行数，不做迁移。用于迁移前确认、迁移后核对。 */
    public Map<String, Object> compare(String h2Path, String mysqlUrl, String mysqlUser, String mysqlPass,
                                       boolean includeKline) {
        return compare(h2Path, "sa", "", mysqlUrl, mysqlUser, mysqlPass, includeKline);
    }

    /** 对比两边行数（源库账号可指定） */
    public Map<String, Object> compare(String h2Path, String h2User, String h2Pass,
                                       String mysqlUrl, String mysqlUser, String mysqlPass,
                                       boolean includeKline) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> tables = new ArrayList<>(BUSINESS_TABLES);
        if (includeKline) {
            tables.add(KLINE_TABLE);
        }
        Map<String, Long> source = new LinkedHashMap<>();
        Map<String, Long> target = new LinkedHashMap<>();
        try (Connection src = openH2(h2Path, h2User, h2Pass)) {
            for (String t : tables) {
                source.put(t, count(src, t));
            }
        } catch (Exception ex) {
            out.put("sourceError", ex.getMessage());
        }
        try (Connection dst = openMysql(mysqlUrl, mysqlUser, mysqlPass)) {
            for (String t : tables) {
                target.put(t, count(dst, t));
            }
        } catch (Exception ex) {
            out.put("targetError", ex.getMessage());
        }
        Map<String, Object> diff = new LinkedHashMap<>();
        boolean same = true;
        for (String t : tables) {
            long s = source.getOrDefault(t, -1L);
            long d = target.getOrDefault(t, -1L);
            diff.put(t, Map.of("h2", s, "mysql", d, "match", s == d));
            if (s != d) {
                same = false;
            }
        }
        out.put("tables", diff);
        out.put("allMatch", same);
        return out;
    }

    // ---------------- 内部实现 ----------------

    private TableResult copyTable(Connection src, Connection dst, String table, boolean truncate) {
        long sourceRows = count(src, table);
        if (sourceRows < 0) {
            // 源库没有这张表（老版本可能没建某些表），跳过而不是报错
            return new TableResult(table, -1, 0, null);
        }
        if (sourceRows == 0) {
            if (truncate) {
                truncateQuietly(dst, table);
            }
            return new TableResult(table, 0, 0, null);
        }
        try {
            if (truncate) {
                truncateQuietly(dst, table);
            }
            // 取两边共有的列：老库可能缺新加的列，只迁交集最安全
            List<String> columns = commonColumns(src, dst, table);
            if (columns.isEmpty()) {
                return new TableResult(table, sourceRows, 0, "源库与目标库没有共同列（表结构差异过大）");
            }

            String colList = String.join(", ", columns);
            String placeholders = String.join(", ", columns.stream().map(c -> "?").toList());
            String selectSql = "SELECT " + colList + " FROM " + table;
            String insertSql = "INSERT INTO " + table + " (" + colList + ") VALUES (" + placeholders + ")";

            long copied = 0;
            try (Statement st = src.createStatement();
                 ResultSet rs = st.executeQuery(selectSql);
                 PreparedStatement ps = dst.prepareStatement(insertSql)) {

                ResultSetMetaData meta = rs.getMetaData();
                int n = meta.getColumnCount();
                int batch = 0;
                while (rs.next()) {
                    for (int i = 1; i <= n; i++) {
                        // setObject 让 JDBC 自己处理类型映射（DATE/TIMESTAMP/DECIMAL 都能过）
                        ps.setObject(i, rs.getObject(i));
                    }
                    ps.addBatch();
                    batch++;
                    if (batch >= 500) {
                        ps.executeBatch();
                        copied += batch;
                        batch = 0;
                    }
                }
                if (batch > 0) {
                    ps.executeBatch();
                    copied += batch;
                }
            }
            return new TableResult(table, sourceRows, copied, null);
        } catch (Exception ex) {
            return new TableResult(table, sourceRows, 0, ex.getMessage());
        }
    }

    /** 两库共有的列。老库缺列时只迁交集，避免 "Unknown column" */
    private List<String> commonColumns(Connection src, Connection dst, String table) throws Exception {
        List<String> srcCols = lowerCase(columns(src, table));
        List<String> dstCols = lowerCase(columns(dst, table));
        List<String> out = new ArrayList<>();
        for (String c : srcCols) {
            if (dstCols.contains(c)) {
                out.add(c);
            }
        }
        return out;
    }

    private List<String> columns(Connection conn, String table) throws Exception {
        List<String> out = new ArrayList<>();
        for (String t : List.of(table, table.toUpperCase(Locale.ROOT), table.toLowerCase(Locale.ROOT))) {
            try (ResultSet rs = conn.getMetaData().getColumns(conn.getCatalog(), null, t, null)) {
                while (rs.next()) {
                    out.add(rs.getString("COLUMN_NAME"));
                }
                if (!out.isEmpty()) {
                    return out;
                }
            }
        }
        return out;
    }

    private List<String> lowerCase(List<String> in) {
        List<String> out = new ArrayList<>();
        for (String s : in) {
            out.add(s.toLowerCase(Locale.ROOT));
        }
        return out;
    }

    private void truncateQuietly(Connection conn, String table) {
        try (Statement st = conn.createStatement()) {
            // MySQL 的 TRUNCATE 不能回滚且隐式提交，这里用 DELETE 保证与外层事务一致；
            // 数据量在几万行级别，DELETE 完全够用。
            st.executeUpdate("DELETE FROM " + table);
        } catch (Exception ex) {
            log.debug("清空 {} 失败（可能表不存在）：{}", table, ex.getMessage());
        }
    }

    private long count(Connection conn, String table) {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (Exception ex) {
            return -1;
        }
    }

    private Connection openH2(String path, String user, String password) throws Exception {
        // AUTO_SERVER=TRUE 允许在服务已运行时读同一个库文件（H2 的文件锁是独占的）
        String url = "jdbc:h2:file:" + path + ";AUTO_SERVER=TRUE;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        Properties p = new Properties();
        // 不写死 sa：H2 的账号同样可以被 DB_USER 覆盖，
        // 写死会导致"用户改过 H2 账号后迁移连不上源库"，而报错信息完全没有指向这一点。
        p.setProperty("user", (user == null || user.isBlank()) ? "sa" : user);
        p.setProperty("password", password == null ? "" : password);
        return DriverManager.getConnection(url, p);
    }

    /** 兼容旧调用：用默认 sa 账号打开 H2 */
    private Connection openH2(String path) throws Exception {
        return openH2(path, "sa", "");
    }

    private Connection openMysql(String url, String user, String pass) throws Exception {
        Properties p = new Properties();
        p.setProperty("user", user);
        p.setProperty("password", pass == null ? "" : pass);
        return DriverManager.getConnection(url, p);
    }

    private String describe(Connection conn) {
        try {
            DatabaseMetaData md = conn.getMetaData();
            return md.getDatabaseProductName() + " " + md.getDatabaseProductVersion();
        } catch (Exception ex) {
            return "未知";
        }
    }
}
