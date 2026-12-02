package com.yan.stockreview.sim;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 启动时准备模拟盘。
 *
 * <p>只做两件事：确保默认股票账户与积存金账户存在。故意<b>不在启动时就去选池</b>——
 * 选池要打东财的全市场接口，启动阶段打容易被限流，而且会让启动变慢。
 * 选池交给盘前 9:00 的定时任务，以及第一次手动/定时决策时按需触发。
 */
@Component
@Order(20)
public class SimBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SimBootstrap.class);

    private final SimAuthService authService;
    private final SimGoldService goldService;

    public SimBootstrap(SimAuthService authService, SimGoldService goldService) {
        this.authService = authService;
        this.goldService = goldService;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            authService.ensureDefaultAccount();
        } catch (Exception ex) {
            log.warn("初始化模拟盘账户失败：{}", ex.getMessage());
        }
        try {
            goldService.ensureAccount();
        } catch (Exception ex) {
            log.warn("初始化积存金模拟账户失败：{}", ex.getMessage());
        }
    }
}
