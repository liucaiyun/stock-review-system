package com.yan.stockreview.config;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 数据库方言适配：把 H2 与 MySQL 的差异收敛到这一个类里。
 *
 * <p><b>为什么需要它</b>：这套系统原本只跑 H2，迁移脚本里用了不少 H2 专有写法：
 * <ul>
 *   <li>{@code CREATE INDEX IF NOT EXISTS ...} —— MySQL <b>不支持</b></li>
 *   <li>{@code ALTER TABLE ... ADD COLUMN IF NOT EXISTS ...} —— MySQL <b>不支持</b></li>
 *   <li>{@code DATEADD('DAY', 1, d)} —— MySQL 是 {@code DATE_ADD(d, INTERVAL 1 DAY)}</li>
 * </ul>
 * 这些在 H2 上跑得好好的，一换 MySQL 就全部报语法错。而 Flyway 迁移是"失败即中止"的，
 * 一条语法错就会让后续迁移全部不执行。
 *
 * <p><b>解决思路</b>：不在 SQL 里写 {@code IF} 分支（那要维护两份脚本，必然走偏），
 * 而是把"先判断存在性、再决定要不要执行"这件事放到 Java 里。
 * 这样一套逻辑同时适用于 H2 和 MySQL，而且判断依据来自 JDBC 元数据，不是猜。
 *
 * <p><b>方言判定</b>：读 {@link DatabaseMetaData#getDatabaseProductName()}，
 * 而不是看配置里写了什么——配置可能写错，实际连上的才对。
 */
public final class DbDialect {

    private static final Logger log = LoggerFactory.getLogger(DbDialect.class);

    /** 已知方言 */
    public enum Kind {
        H2,
        MYSQL,
        /** 其他库：只做最保守的操作，不做方言特化 */
        OTHER
    }

    private DbDialect() {}

    /** 从数据源探测方言。连不上时返回 OTHER，让调用方走保守路径而不是崩掉。 */
    public static Kind detect(DataSource dataSource) {
        try (Connection conn = dataSource.getConnection()) {
            return detect(conn);
        } catch (Exception ex) {
            log.warn("探测数据库方言失败：{}", ex.getMessage());
            return Kind.OTHER;
        }
    }

    public static Kind detect(Connection conn) {
        try {
            String product = conn.getMetaData().getDatabaseProductName();
            if (product == null) {
                return Kind.OTHER;
            }
            String p = product.toLowerCase(Locale.ROOT);
            if (p.contains("h2")) {
                return Kind.H2;
            }
            if (p.contains("mysql") || p.contains("mariadb")) {
                return Kind.MYSQL;
            }
            return Kind.OTHER;
        } catch (SQLException ex) {
            return Kind.OTHER;
        }
    }

    /** 人类可读的方言名，用于日志和 /api/meta 展示 */
    public static String describe(DataSource dataSource) {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData md = conn.getMetaData();
            return md.getDatabaseProductName() + " " + md.getDatabaseProductVersion();
        } catch (Exception ex) {
            return "未知（" + ex.getMessage() + "）";
        }
    }

    // ---------------------------------------------------------------
    // 索引
    // ---------------------------------------------------------------

    /**
     * 若索引不存在则创建。
     *
     * <p>不用 {@code CREATE INDEX IF NOT EXISTS}，因为 MySQL 不支持这个语法。
     * 改成先用元数据查存在性：存在就跳过，不存在才建。
     *
     * @param unique true 建唯一索引
     * @return true 表示本次真的创建了
     */
    public static boolean createIndexIfMissing(Connection conn, String table, String indexName,
                                               List<String> columns, boolean unique) {
        try {
            if (indexExists(conn, table, indexName)) {
                return false;
            }
            String cols = String.join(", ", columns);
            String sql = "CREATE " + (unique ? "UNIQUE " : "") + "INDEX " + indexName
                    + " ON " + table + " (" + cols + ")";
            try (Statement st = conn.createStatement()) {
                st.execute(sql);
            }
            log.debug("已创建索引 {} on {}({})", indexName, table, cols);
            return true;
        } catch (SQLException ex) {
            log.warn("创建索引 {} 失败：{}", indexName, ex.getMessage());
            return false;
        }
    }

    /**
     * 索引是否已存在。
     *
     * <p>用 {@link DatabaseMetaData#getIndexInfo} 而不是查 information_schema：
     * 前者跨库通用，后者每个库的表名/字段名都不一样。
     */
    public static boolean indexExists(Connection conn, String table, String indexName) {
        // H2 与 MySQL 的元数据大小写处理不同，这里统一按不区分大小写比较
        String want = indexName.toLowerCase(Locale.ROOT);
        String wantTable = table.toLowerCase(Locale.ROOT);
        for (String t : tableNameVariants(table)) {
            try (ResultSet rs = conn.getMetaData().getIndexInfo(conn.getCatalog(), null, t, false, true)) {
                while (rs.next()) {
                    String idx = rs.getString("INDEX_NAME");
                    if (idx != null && idx.toLowerCase(Locale.ROOT).equals(want)) {
                        return true;
                    }
                }
            } catch (SQLException ignore) {
                // 换下一个大小写变体继续试
            }
        }
        return false;
    }

    /**
     * 表名的可能写法。
     *
     * <p>H2 存的是大写（未加引号时），MySQL 在 Linux 上区分大小写、Windows 上不区分。
     * 元数据 API 对表名大小写敏感，所以把几种常见形态都试一遍，比死记某个库的规则可靠。
     */
    private static List<String> tableNameVariants(String table) {
        Set<String> out = new LinkedHashSet<>();
        out.add(table);
        out.add(table.toLowerCase(Locale.ROOT));
        out.add(table.toUpperCase(Locale.ROOT));
        return new ArrayList<>(out);
    }

    // ---------------------------------------------------------------
    // 列
    // ---------------------------------------------------------------

    /** 列是否已存在 */
    public static boolean columnExists(Connection conn, String table, String column) {
        String want = column.toLowerCase(Locale.ROOT);
        for (String t : tableNameVariants(table)) {
            try (ResultSet rs = conn.getMetaData().getColumns(conn.getCatalog(), null, t, null)) {
                while (rs.next()) {
                    String c = rs.getString("COLUMN_NAME");
                    if (c != null && c.toLowerCase(Locale.ROOT).equals(want)) {
                        return true;
                    }
                }
            } catch (SQLException ignore) {
                // 换下一个变体
            }
        }
        return false;
    }

    /**
     * 若列不存在则添加。
     *
     * @param ddlType 完整类型声明，如 {@code DATE}、{@code INT}、{@code VARCHAR(64)}
     */
    public static boolean addColumnIfMissing(Connection conn, String table, String column, String ddlType) {
        try {
            if (columnExists(conn, table, column)) {
                return false;
            }
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + ddlType);
            }
            log.debug("已添加列 {}.{} {}", table, column, ddlType);
            return true;
        } catch (SQLException ex) {
            log.warn("添加列 {}.{} 失败：{}", table, column, ex.getMessage());
            return false;
        }
    }

    // ---------------------------------------------------------------
    // 日期运算
    // ---------------------------------------------------------------

    /**
     * 生成"某列加 N 天"的 SQL 表达式。
     *
     * <p>这是 H2 和 MySQL 差异最大的一处：
     * <ul>
     *   <li>H2：{@code DATEADD('DAY', 1, col)}</li>
     *   <li>MySQL：{@code DATE_ADD(col, INTERVAL 1 DAY)}</li>
     * </ul>
     * 参数 {@code col} 由调用方控制，必须是代码里写死的列名（不接收外部输入），避免拼接注入。
     */
    public static String datePlusDays(Kind kind, String column, int days) {
        switch (kind) {
            case MYSQL:
                return "DATE_ADD(" + column + ", INTERVAL " + days + " DAY)";
            case H2:
            default:
                return "DATEADD('DAY', " + days + ", " + column + ")";
        }
    }

    // ---------------------------------------------------------------
    // 建库（MySQL 需要先有 database，H2 不需要）
    // ---------------------------------------------------------------

    /**
     * MySQL 下检查目标库是否存在，不存在时给一条可直接执行的建库语句。
     *
     * <p>不自动建库：建库属于运维动作，需要账号有 CREATE 权限，
     * 而且字符集/排序规则一旦选错，后面迁移都会带着错。所以只在日志里给出语句，由人确认后执行。
     */
    public static String suggestCreateDatabase(String dbName) {
        return "CREATE DATABASE IF NOT EXISTS `" + dbName + "` "
                + "DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;";
    }
}
