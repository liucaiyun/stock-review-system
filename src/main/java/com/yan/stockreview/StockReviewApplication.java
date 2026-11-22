package com.yan.stockreview;

import com.yan.stockreview.config.SecretConfigLocator;
import java.util.TimeZone;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 股票复盘系统入口。启动后访问 http://localhost:8088
 */
@SpringBootApplication
@EnableScheduling
public class StockReviewApplication {
    public static void main(String[] args) {
        // 必须最先执行：读取 config/secret.properties 并注入系统属性。
        // 系统属性优先级高于 jar 内的 application.properties，能盖掉那里的空占位。
        // 不用 spring.config.import 是因为它对相对路径/占位符的解析时机不可控，
        // 从非项目目录启动时会静默读不到（详见 SecretConfigLocator 的注释）。
        SecretConfigLocator.load();
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
        SpringApplication.run(StockReviewApplication.class, args);
    }
}
