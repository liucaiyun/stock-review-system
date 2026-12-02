package com.yan.stockreview;

import com.yan.stockreview.config.SecretConfigLocator;
import java.util.TimeZone;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 股票复盘系统入口。启动后访问 http://localhost:8088
 *
 * <p><b>配置外置</b>：{@code config/secret.properties} 会在 Spring 启动时注册为属性源，
 * 所以「改配置不用重新打包」——把 jar 和 config 目录一起拷到目标机器，
 * 改 config 里的文件，重启 jar 即可生效。
 */
@SpringBootApplication
@EnableScheduling
public class StockReviewApplication {

    public static void main(String[] args) {
        // 时区必须先设：后面所有 LocalDate/LocalDateTime 都依赖它
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));

        SpringApplication app = new SpringApplication(StockReviewApplication.class);
        // 在 Spring 准备好环境、但还没创建任何 bean 时挂上外部配置源。
        // 用 initializers 而不是在 run() 之后设置：bean 创建时就要读到配置，
        // 晚了会导致 @Value 注入到默认值。
        app.addInitializers(ctx -> SecretConfigLocator.attachTo(ctx.getEnvironment()));
        app.run(args);
    }
}
