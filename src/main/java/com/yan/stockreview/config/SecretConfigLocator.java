package com.yan.stockreview.config;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.CodeSource;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * 读取私有配置文件（AI Key 等），注入为系统属性。
 *
 * <p><b>为什么不用 spring.config.import / additional-location</b>：
 * 这两个机制都试过，行为不可控：
 * <ul>
 *   <li>{@code spring.config.import=optional:file:./config/...} 里的相对路径
 *       是相对<b>进程工作目录</b>的，从别的目录启动就读不到；</li>
 *   <li>想在 import 路径里写 {@code ${secret.dir}} 占位符 —— 不生效，
 *       import 在占位符可解析之前就被处理了；</li>
 *   <li>{@code spring.config.additional-location} 用系统属性或命令行传都实测无效
 *       （Boot 3 里它对目录的解析规则和默认搜索路径会互相干扰）。</li>
 * </ul>
 * 与其和框架的解析顺序较劲，不如自己读文件、自己注入——行为完全确定，而且能写测试。
 *
 * <p><b>为什么用系统属性注入</b>：Spring 的属性源优先级里，
 * 系统属性高于 jar 内的 {@code application.properties}，
 * 所以注入后能盖掉那里面的空占位 {@code sim.ai.api-key=${DEEPSEEK_API_KEY:}}。
 *
 * <p><b>查找顺序</b>（先找到先用，避免多个文件互相覆盖产生困惑）：
 * <ol>
 *   <li>{@code <jar 所在目录>/config/secret.properties} —— 正常部署位置</li>
 *   <li>{@code <工作目录>/config/secret.properties} —— restart.bat 在项目根启动时</li>
 *   <li>{@code <工作目录>/secret.properties} —— 允许直接放工作目录</li>
 * </ol>
 *
 * <p><b>环境变量优先</b>：{@code DEEPSEEK_API_KEY} 存在时以它为准，
 * 方便临时切换 Key 而不改文件。
 */
public final class SecretConfigLocator {

    /** 允许从私有文件注入的 key 白名单。用白名单而不是全量注入，避免这个文件变成「第二个全局配置」 */
    private static final List<String> ALLOWED_KEYS = List.of(
            "sim.ai.api-key",
            "sim.ai.model",
            "sim.ai.base-url",
            "sim.ai.timeout-seconds",
            "sim.ai.enabled",
            // 数据库凭证：同样属于不能进 Git 的信息
            "spring.datasource.username",
            "spring.datasource.password",
            "spring.datasource.url",
            "DB_HOST",
            "DB_PORT",
            "DB_NAME",
            "DB_USER",
            "DB_PASSWORD"
    );

    /** 与环境变量同名的场景：环境变量存在时优先 */
    private static final String ENV_API_KEY = "DEEPSEEK_API_KEY";

    private SecretConfigLocator() {}

    /**
     * 读取私有配置并注入系统属性。由 {@code main} 在 Spring 启动前调用。
     *
     * @return 是否成功找到并读取了文件
     */
    public static boolean load() {
        File file = locate();
        if (file == null) {
            // 没文件是正常情况：可能只用环境变量，或暂时不用 AI
            applyEnvApiKey();
            System.out.println("[SecretConfig] 未找到 secret.properties，"
                    + "查找根目录=" + describeBases());
            return false;
        }
        Properties props = new Properties();
        try (var in = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            props.load(in);
        } catch (IOException ex) {
            System.out.println("[SecretConfig] 读取失败 " + file.getAbsolutePath() + " : " + ex.getMessage());
            applyEnvApiKey();
            return false;
        }

        int applied = 0;
        for (String key : ALLOWED_KEYS) {
            String value = props.getProperty(key);
            if (value == null || value.isBlank()) {
                continue;
            }
            // 已通过命令行 -D 显式指定时不覆盖
            if (System.getProperty(key) != null) {
                continue;
            }
            System.setProperty(key, value.trim());
            applied++;
        }
        // 环境变量优先于文件
        applyEnvApiKey();

        boolean hasKey = System.getProperty("sim.ai.api-key") != null
                && !System.getProperty("sim.ai.api-key").isBlank();
        // 这里必须用 stdout：main() 执行时日志系统还没初始化，logger 输出会被丢弃
        System.out.println("[SecretConfig] 已加载 " + file.getAbsolutePath()
                + "，应用 " + applied + " 项，AI Key " + (hasKey ? "已配置" : "未配置"));
        return true;
    }

    /** 诊断用：把候选根目录列出来，方便判断为什么没找到 */
    private static String describeBases() {
        StringBuilder sb = new StringBuilder();
        for (File b : candidateBases()) {
            if (sb.length() > 0) {
                sb.append(" | ");
            }
            sb.append(b.getAbsolutePath());
        }
        return sb.toString();
    }

    /** 环境变量存在时覆盖，保证「环境变量 > 文件」的优先级 */
    private static void applyEnvApiKey() {
        String env = System.getenv(ENV_API_KEY);
        if (env != null && !env.isBlank()) {
            System.setProperty("sim.ai.api-key", env.trim());
        }
    }

    /** 按优先级找配置文件 */
    private static File locate() {
        for (File base : candidateBases()) {
            File f = new File(new File(base, "config"), "secret.properties");
            if (f.isFile()) {
                return f;
            }
        }
        for (File base : candidateBases()) {
            File f = new File(base, "secret.properties");
            if (f.isFile()) {
                return f;
            }
        }
        return null;
    }

    /** 候选根目录：jar 所在目录 → jar 上一级 → 进程工作目录 */
    private static List<File> candidateBases() {
        List<File> bases = new java.util.ArrayList<>(4);
        File jar = jarDir();
        if (jar != null) {
            bases.add(jar);
            // jar 通常在 target/ 下，config/ 在项目根 —— 所以要往上一级找。
            // 这一条是实测出来的：只查 jar 同级会漏掉「项目根/config」这种正常布局。
            File parent = jar.getParentFile();
            if (parent != null) {
                bases.add(parent);
            }
        }
        File cwd = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
        if (bases.stream().noneMatch(b -> b.getAbsolutePath().equals(cwd.getAbsolutePath()))) {
            bases.add(cwd);
        }
        return bases;
    }

    /**
     * 定位 jar 所在目录。
     *
     * <p>这里有两种方式，必须都用：
     * <ol>
     *   <li><b>{@code sun.java.command} 系统属性</b>：值是「启动命令」，
     *       形如 {@code /path/app.jar --server.port=8088}。取第一段就是 jar 的绝对路径。
     *       这是最可靠的一条——Spring Boot fat jar 场景下也成立。</li>
     *   <li><b>CodeSource</b>：普通 jar 和 IDE（classes 目录）可用，
     *       但 <b>Spring Boot fat jar 下会失效</b>：类是从 BOOT-INF/classes 加载的，
     *       CodeSource 指向嵌套路径而非磁盘上的 jar 文件。</li>
     * </ol>
     * 之前只用了 CodeSource，导致从其他目录启动时定位不到 jar，表现为「填了 key 却显示未配置」。
     * 这个 bug 的教训是：定位自身位置不能只依赖一种机制。
     */
    private static File jarDir() {
        File fromCommand = fromJavaCommand();
        if (fromCommand != null) {
            return fromCommand;
        }
        return fromCodeSource();
    }

    /** 从 sun.java.command 解析启动 jar 所在目录 */
    private static File fromJavaCommand() {
        try {
            String cmd = System.getProperty("sun.java.command");
            if (cmd == null || cmd.isBlank()) {
                return null;
            }
            // 形如 "/E:/app/app.jar --arg1=v1"，第一段（去引号）就是 jar 路径
            String first = cmd.trim().split("\\s+")[0].replace("\"", "");
            if (first.endsWith(".jar")) {
                File jar = new File(first);
                if (!jar.isAbsolute()) {
                    jar = new File(System.getProperty("user.dir", "."), first);
                }
                File parent = jar.getAbsoluteFile().getParentFile();
                if (parent != null && parent.isDirectory()) {
                    return parent;
                }
            }
        } catch (RuntimeException ignore) {
            // 落到下一个策略
        }
        return null;
    }

    private static File fromCodeSource() {
        try {
            CodeSource cs = SecretConfigLocator.class.getProtectionDomain().getCodeSource();
            if (cs == null || cs.getLocation() == null) {
                return null;
            }
            File loc = new File(cs.getLocation().toURI());
            // jar 运行时 loc 是 jar 文件；IDE 里是 classes 目录
            if (loc.isFile()) {
                return loc.getParentFile();
            }
            File cursor = loc;
            for (int i = 0; i < 6 && cursor != null; i++) {
                if (new File(cursor, "pom.xml").isFile()) {
                    return cursor;
                }
                cursor = cursor.getParentFile();
            }
            return loc;
        } catch (URISyntaxException | RuntimeException ex) {
            return null;
        }
    }

    /** 诊断用：说明最终 Key 从哪来 */
    public static Map<String, String> diagnose() {
        String key = System.getProperty("sim.ai.api-key");
        String source;
        if (System.getenv(ENV_API_KEY) != null && !System.getenv(ENV_API_KEY).isBlank()) {
            source = "环境变量 " + ENV_API_KEY;
        } else if (key != null && !key.isBlank()) {
            File f = locate();
            source = f == null ? "系统属性" : "文件 " + f.getAbsolutePath();
        } else {
            source = "未配置";
        }
        return Map.of("source", source, "hasKey", String.valueOf(key != null && !key.isBlank()));
    }
}
