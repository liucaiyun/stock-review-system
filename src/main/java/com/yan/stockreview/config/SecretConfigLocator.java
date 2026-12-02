package com.yan.stockreview.config;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * 外部私有配置加载器：把 {@code config/secret.properties} 变成标准 Spring 属性源。
 *
 * <p><b>为什么需要它</b>：这套程序要在另一台机器上「jar + config 目录」直接跑，
 * 需求是<b>改配置不改代码、不重新打包</b>。所以配置必须能从 jar 外部读到。
 *
 * <h3>为什么不用 spring.config.import / additional-location</h3>
 * 这两个机制都试过，行为不可控：
 * <ul>
 *   <li>{@code spring.config.import=optional:file:./config/...} 的相对路径
 *       是相对<b>进程工作目录</b>的，从别的目录启动就读不到；</li>
 *   <li>想在 import 路径里写 {@code ${secret.dir}} 占位符 —— 不生效，
 *       import 在占位符可解析之前就被处理了；</li>
 *   <li>{@code spring.config.additional-location} 用系统属性或命令行传都实测无效
 *       （Boot 3 里它对目录的解析规则和默认搜索路径会互相干扰）。</li>
 * </ul>
 * 与其和框架的解析顺序较劲，不如自己读文件、自己注册属性源——行为完全确定，而且能写测试。
 *
 * <h3>为什么注册属性源而不是注入系统属性</h3>
 * 早期版本只把白名单里的 key 注入成系统属性，结果是「加了新配置项却不生效」——
 * 邮件配置就踩过这个坑（文件读了、值也解析了，但没在白名单里，静默失效）。
 * 现在改成 {@link PropertiesPropertySource}，<b>任何 key 都生效</b>，不再需要维护白名单。
 *
 * <h3>优先级</h3>
 * 本属性源插在 {@link StandardEnvironment} 的最后（低于系统属性、环境变量、命令行参数），
 * 也就是说：
 * <pre>
 *   命令行 --key=value  >  环境变量  >  jvm -Dkey=value  >  config/secret.properties  >  jar 内 application.properties
 * </pre>
 * 这个顺序符合直觉：临时覆盖用命令行，长期配置放文件。
 *
 * <h3>查找顺序</h3>
 * 先找到先用，避免多个文件互相覆盖产生困惑：
 * <ol>
 *   <li>{@code <jar 所在目录>/config/secret.properties} —— 正常部署位置（jar 与 config 同级）</li>
 *   <li>{@code <jar 上一级>/config/secret.properties} —— jar 在 target/ 或 bin/ 下的情况</li>
 *   <li>{@code <工作目录>/config/secret.properties} —— 从项目根目录启动时</li>
 *   <li>{@code <工作目录>/secret.properties} —— 允许直接放工作目录</li>
 * </ol>
 */
public final class SecretConfigLocator {

    private static final String FILE_NAME = "secret.properties";

    /** 与环境变量同名的场景：环境变量存在时优先 */
    private static final String ENV_API_KEY = "DEEPSEEK_API_KEY";

    /** 属性源名字，出现在 Spring 的 /actuator/env 里便于确认是否加载成功 */
    public static final String SOURCE_NAME = "secretConfigFile";

    private static volatile File loadedFrom;
    private static volatile int loadedCount;

    private SecretConfigLocator() {}

    /**
     * 读取私有配置并注册为 Spring 属性源。由 {@code main} 在 Spring 启动前调用。
     *
     * @return 找到的属性源；没找到文件时返回 {@code null}
     */
    public static PropertiesPropertySource load() {
        File file = locate();
        if (file == null) {
            // 没文件是正常情况：可能只用环境变量，或暂时不用 AI
            System.out.println("[SecretConfig] 未找到 " + FILE_NAME + "，查找根目录=" + describeBases());
            return null;
        }
        Properties props = new Properties();
        try (var in = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            props.load(in);
        } catch (IOException ex) {
            System.out.println("[SecretConfig] 读取失败 " + file.getAbsolutePath() + " : " + ex.getMessage());
            return null;
        }

        // 环境变量优先：DEEPSEEK_API_KEY 存在时覆盖文件里的 sim.ai.api-key
        String envKey = System.getenv(ENV_API_KEY);
        if (envKey != null && !envKey.isBlank()) {
            props.setProperty("sim.ai.api-key", envKey.trim());
        }

        loadedFrom = file;
        loadedCount = props.size();

        // 这里必须用 stdout：main() 执行时日志系统还没初始化，logger 输出会被丢弃
        System.out.println("[SecretConfig] 已加载 " + file.getAbsolutePath()
                + "，共 " + loadedCount + " 项配置");

        // 0 项 = 用户直接复制了模板但没填任何值（模板全是注释行）。
        // 这种情况必须明确提示，否则他会以为「配置好了」，然后在 AI 不工作、
        // 邮件收不到时反复排查代码——而真正原因是文件里一个有效项都没有。
        if (loadedCount == 0) {
            System.out.println("[SecretConfig] ⚠ 该文件里没有任何有效配置项（可能只是复制了模板）。");
            System.out.println("[SecretConfig]   需要哪些功能就取消对应行的注释并填值，例如：");
            System.out.println("[SecretConfig]     sim.ai.api-key=sk-xxx");
            System.out.println("[SecretConfig]     stock.mail.enabled=true");
            System.out.println("[SecretConfig]   不填也能启动，但 AI 与邮件功能不可用。");
        }
        return new PropertiesPropertySource(SOURCE_NAME, props);
    }

    /**
     * 把它插入属性源列表，位置在「系统环境变量之后、classpath 配置之前」。
     *
     * <p><b>这个位置不能随意选</b>，它决定了谁能覆盖谁：
     * <pre>
     *   1. 命令行 --key=value      ← 最高（临时覆盖用）
     *   2. 系统属性 -Dkey=value
     *   3. 系统环境变量
     *   4. config/secret.properties  ← 插在这里（日常配置放这）
     *   5. jar 内 application.properties ← 最低（出厂默认值）
     * </pre>
     *
     * <p>早期版本错用 {@code addLast}（放到最末尾），结果外部文件的优先级比 jar 内默认值还低，
     * 表现为「改了 config 却没生效」。必须 {@code addAfter(systemEnvironment)}。
     */
    public static void attachTo(org.springframework.core.env.ConfigurableEnvironment env) {
        PropertiesPropertySource source = load();
        if (source == null) {
            return;
        }
        var sources = env.getPropertySources();
        if (sources.contains(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
            sources.addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, source);
        } else {
            // 理论上不会发生（StandardEnvironment 一定带这一项），兜底放最前
            sources.addFirst(source);
        }
    }

    /** 上次加载的文件路径（诊断用，未加载时为 null） */
    public static File loadedFile() {
        return loadedFrom;
    }

    /** 上次加载的配置项数量（诊断用） */
    public static int loadedCount() {
        return loadedCount;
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

    /** 按优先级找配置文件 */
    static File locate() {
        for (File base : candidateBases()) {
            File f = new File(new File(base, "config"), FILE_NAME);
            if (f.isFile()) {
                return f;
            }
        }
        for (File base : candidateBases()) {
            File f = new File(base, FILE_NAME);
            if (f.isFile()) {
                return f;
            }
        }
        return null;
    }

    /** 候选根目录：jar 所在目录 → jar 上一级 → 进程工作目录 */
    private static List<File> candidateBases() {
        List<File> bases = new ArrayList<>(4);
        File jar = jarDir();
        if (jar != null) {
            bases.add(jar);
            // jar 通常在 target/ 或 bin/ 下，config/ 在上一级 —— 所以要往上找。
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
}
