package com.yan.stockreview.tool;

import com.yan.stockreview.config.DataMigrator;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * 独立的数据迁移命令行工具：把 H2 库整体搬到 MySQL。
 *
 * <p><b>为什么不放进 Spring 启动流程</b>：搬迁要同时持有源库和目标库的连接，
 * 而正常启动时 Hibernate 已经占着 H2 文件锁。放在独立进程里跑，
 * 逻辑简单得多，也不会因为迁移失败把服务启动搞挂。
 *
 * <p>用法（在项目根目录）：
 * <pre>
 *   migrate-to-mysql.bat                     # 用 config/secret.properties 里的 MySQL 配置
 *   migrate-to-mysql.bat --compare           # 只对比两边行数，不写数据
 *   migrate-to-mysql.bat --with-kline        # 连历史 K 线一起搬（几十万行，慢）
 *   migrate-to-mysql.bat --append            # 不清空目标表，直接追加（仅首次导入用）
 * </pre>
 *
 * <p>退出码：0 成功；1 失败（便于在脚本里判断）。
 */
public final class MigrateToMysql {

    public static void main(String[] args) {
        boolean compareOnly = has(args, "--compare");
        boolean includeKline = has(args, "--with-kline");
        boolean append = has(args, "--append");

        System.out.println("==============================================");
        System.out.println(" H2 -> MySQL 数据迁移");
        System.out.println("==============================================");

        // 读取私有配置（与主程序用同一套规则，避免两处各写一套）
        Config cfg = Config.load();
        if (!cfg.ok()) {
            System.err.println("[错误] " + cfg.error);
            System.exit(1);
        }

        System.out.println("源库   : " + cfg.h2Path + "（H2 文件）");
        System.out.println("目标库 : " + cfg.mysqlUrl);
        System.out.println("模式   : " + (compareOnly ? "仅对比行数" : (append ? "追加写入" : "清空后写入"))
                + (includeKline ? " + 含历史K线" : ""));
        System.out.println();

        // 源库文件必须存在，否则一定是路径错了，提前拦住
        File dbFile = new File(cfg.h2Path + ".mv.db");
        if (!dbFile.isFile()) {
            System.err.println("[错误] 找不到 H2 库文件：" + dbFile.getAbsolutePath());
            System.err.println("       如果你已经把库放在别处，请在 config/secret.properties 里设置 DB_DIR");
            System.exit(1);
        }

        DataMigrator migrator = new DataMigrator(null);

        if (compareOnly) {
            var cmp = migrator.compare(cfg.h2Path, cfg.h2User, cfg.h2Pass,
                    cfg.mysqlUrl, cfg.mysqlUser, cfg.mysqlPass, includeKline);
            System.out.println("表名                          H2    MySQL   一致");
            System.out.println("--------------------------------------------------");
            @SuppressWarnings("unchecked")
            var tables = (java.util.Map<String, java.util.Map<String, Object>>) cmp.get("tables");
            if (tables != null) {
                for (var e : tables.entrySet()) {
                    var v = e.getValue();
                    System.out.printf("%-28s %6s %8s   %s%n",
                            e.getKey(), v.get("h2"), v.get("mysql"),
                            Boolean.TRUE.equals(v.get("match")) ? "OK" : "差异");
                }
            }
            System.out.println("--------------------------------------------------");
            System.out.println("全部一致: " + cmp.get("allMatch"));
            System.exit(Boolean.TRUE.equals(cmp.get("allMatch")) ? 0 : 1);
        }

        var report = migrator.h2ToMysql(cfg.h2Path, cfg.h2User, cfg.h2Pass,
                cfg.mysqlUrl, cfg.mysqlUser, cfg.mysqlPass,
                !append, includeKline);

        System.out.println();
        if (!report.ok()) {
            System.err.println("[失败] " + report.error());
            System.exit(1);
        }

        System.out.println("表名                          源行数   已迁移   状态");
        System.out.println("------------------------------------------------------");
        long failed = 0;
        for (var t : report.tables()) {
            String status = t.ok() ? "OK" : "失败: " + truncate(t.error(), 40);
            if (!t.ok()) {
                failed++;
            }
            System.out.printf("%-26s %8d %8d   %s%n", t.table(), t.sourceRows(), t.copiedRows(), status);
        }
        System.out.println("------------------------------------------------------");
        System.out.printf("合计迁移 %d 行，耗时 %.1f 秒%n", report.totalRows(), report.elapsedMs() / 1000.0);
        if (failed > 0) {
            System.err.println("有 " + failed + " 张表迁移失败，请检查上面的错误信息");
            System.exit(1);
        }
        System.out.println();
        System.out.println("迁移完成。现在用 MySQL 启动：");
        System.out.println("  restart.bat --mysql");
        System.exit(0);
    }

    private static boolean has(String[] args, String flag) {
        for (String a : args) {
            if (flag.equalsIgnoreCase(a)) {
                return true;
            }
        }
        return false;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /**
     * 迁移所需配置。
     *
     * <p>刻意不启动 Spring 上下文：迁移是纯 JDBC 操作，
     * 拉一个 Spring 进来只会让启动慢好几秒，还容易和运行中的服务抢 H2 文件锁。
     */
    private record Config(boolean ok, String error, String h2Path, String h2User, String h2Pass,
                          String mysqlUrl, String mysqlUser, String mysqlPass) {

        static Config load() {
            // 1) 找 secret.properties（与 SecretConfigLocator 相同的查找顺序）
            Properties p = new Properties();
            File secret = findSecret();
            if (secret != null) {
                try (InputStream in = new FileInputStream(secret)) {
                    p.load(new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
                } catch (Exception ex) {
                    return new Config(false, "读取 " + secret + " 失败：" + ex.getMessage(),
                            null, null, null, null, null, null);
                }
            }

            // 2) 环境变量优先（与主程序一致的优先级）
            String host = env("DB_HOST", p.getProperty("DB_HOST", "127.0.0.1"));
            String port = env("DB_PORT", p.getProperty("DB_PORT", "3306"));
            String name = env("DB_NAME", p.getProperty("DB_NAME", "stock_review"));
            String user = env("DB_USER", p.getProperty("DB_USER", "root"));
            String pass = env("DB_PASSWORD", p.getProperty("DB_PASSWORD", ""));

            if (pass.isEmpty()) {
                return new Config(false,
                        "未配置 MySQL 密码。请在 config/secret.properties 里设置 DB_PASSWORD=你的密码，"
                                + "或先临时设置环境变量 DB_PASSWORD", null, null, null, null, null, null);
            }

            String dbDir = env("DB_DIR", p.getProperty("DB_DIR", "./data"));
            String h2Path = dbDir.endsWith("/") || dbDir.endsWith("\\")
                    ? dbDir + "stock-review"
                    : dbDir + "/stock-review";

            // H2 源库凭证单独取：DB_USER 是给 MySQL 用的，
            // 直接复用它会在"用户把 H2 也改了账号"时混淆语义。
            // 需要时用 H2_USER / H2_PASSWORD 覆盖，默认 sa / 空密码（与 application-h2.properties 一致）。
            String h2User = env("H2_USER", "sa");
            String h2Pass = env("H2_PASSWORD", "");

            String url = "jdbc:mysql://" + host + ":" + port + "/" + name
                    + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai"
                    + "&allowPublicKeyRetrieval=true&useSSL=false&rewriteBatchedStatements=true";

            return new Config(true, null, h2Path, h2User, h2Pass, url, user, pass);
        }

        private static String env(String key, String fallback) {
            String v = System.getenv(key);
            return (v == null || v.isBlank()) ? fallback : v.trim();
        }

        /** 与 SecretConfigLocator 相同的查找顺序：jar 目录 → 上一级 → 工作目录 */
        private static File findSecret() {
            String[] bases = {
                    System.getProperty("app.home", ""),
                    System.getProperty("user.dir", "."),
                    "."
            };
            for (String b : bases) {
                if (b == null || b.isBlank()) {
                    continue;
                }
                File f = new File(new File(b, "config"), "secret.properties");
                if (f.isFile()) {
                    return f;
                }
            }
            return null;
        }
    }

    private MigrateToMysql() {}
}
