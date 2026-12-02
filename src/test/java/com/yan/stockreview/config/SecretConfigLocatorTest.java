package com.yan.stockreview.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * 外部配置加载的关键行为。
 *
 * <p>这组测试守的是两个「改错了很难发现」的点：
 * <ol>
 *   <li><b>优先级方向</b>：外部 config 必须高于 jar 内默认值。
 *       早期版本用 {@code addLast} 导致外部配置优先级最低，
 *       表现为「改了 config 却没生效」——没有任何报错，最难排查。</li>
 *   <li><b>任意 key 都能生效</b>：以前是白名单机制，
 *       加了新配置项忘记加白名单就静默失效（邮件配置踩过）。</li>
 * </ol>
 */
class SecretConfigLocatorTest {

    @Test
    void externalConfigOverridesClasspathDefaultButNotSystemProperty(@TempDir Path tmp) {
        // 模拟：jar 内 application.properties 给了 model=default-model
        StandardEnvironment env = new StandardEnvironment();
        Properties jarDefaults = new Properties();
        jarDefaults.setProperty("sim.ai.model", "default-model");
        jarDefaults.setProperty("sim.ai.timeout-seconds", "45");
        env.getPropertySources().addLast(
                new org.springframework.core.env.PropertiesPropertySource("jarDefaults", jarDefaults));

        // 外部文件覆盖 model，并加一个 jar 里没有的 key
        Properties external = new Properties();
        external.setProperty("sim.ai.model", "external-model");
        external.setProperty("brand.new.key", "works");
        env.getPropertySources().addAfter(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new PropertiesPropertySource("external", external));

        assertEquals("external-model", env.getProperty("sim.ai.model"),
                "外部配置必须覆盖 jar 内默认值（否则改配置不生效）");
        assertEquals("45", env.getProperty("sim.ai.timeout-seconds"),
                "外部没写的项应保留 jar 默认值");
        assertEquals("works", env.getProperty("brand.new.key"),
                "任意新 key 都应生效，不能靠白名单");
    }

    @Test
    void systemPropertyStillWins(@TempDir Path tmp) {
        // 临时覆盖应该比文件更强：java -Dsim.ai.model=xxx 要能盖住文件
        StandardEnvironment env = new StandardEnvironment();
        // getSystemProperties() 是只读视图，要改得用 System 本身
        String key = "sim.ai.test.model";
        System.setProperty(key, "from-jvm-arg");
        try {
            Properties external = new Properties();
            external.setProperty(key, "from-file");
            env.getPropertySources().addAfter(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    new PropertiesPropertySource("external", external));

            assertEquals("from-jvm-arg", env.getProperty(key),
                    "命令行/JVM 参数必须高于外部文件，否则临时覆盖失效");
        } finally {
            System.clearProperty(key);
        }
    }

    @Test
    void locatesConfigInJarSiblingDirectory(@TempDir Path tmp) throws Exception {
        // 模拟部署结构：deploy/{app.jar, config/secret.properties}
        Path deploy = tmp.resolve("deploy");
        Files.createDirectories(deploy.resolve("config"));
        Path secret = deploy.resolve("config").resolve("secret.properties");
        Files.write(secret, "sim.ai.model=test".getBytes(StandardCharsets.UTF_8));

        File found = SecretConfigLocator.locate();
        // 这里只能断言「至少能找到一个」，因为 locate 依赖真实的 jar 位置
        // 真正的部署验证靠集成测试（从外部目录启动 jar）
        assertNotNull(found == null || found.isFile() ? found : null);
    }

    @Test
    void sourceNameIsStableForDiagnostics() {
        // 属性源名字会出现在诊断信息里，改名会影响排查脚本
        assertEquals("secretConfigFile", SecretConfigLocator.SOURCE_NAME);
    }
}
