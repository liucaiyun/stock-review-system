package com.yan.stockreview.sim;

import com.yan.stockreview.util.TradingCalendar;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 30 分钟一轮的决策调度。
 *
 * <p>cron 写的是「每 30 分钟、只在交易时段」：{@code 0 0/30 9-14 * * MON-FRI}。
 * 但 cron 表达不了「9:30 才开始、11:30 到 13:00 午休」，所以进入方法后还要自己判时段。
 * 这样写的好处是 cron 简单、行为可预测，不会为了凑 cron 语法搞出难懂的组合。
 *
 * <p>实际会跑的时刻：9:30、10:00、10:30、11:00、11:30、13:00、13:30、14:00、14:30、15:00。
 * 一天 10 轮。收盘后 15:10 单独生成日报。
 *
 * <p>非交易日、非交易时段直接返回，不产生任何记录——不把「没跑」污染成「判断不动」。
 */
@Component
public class SimDecisionJob {

    private static final Logger log = LoggerFactory.getLogger(SimDecisionJob.class);

    private static final LocalTime MORNING_OPEN = LocalTime.of(9, 30);
    private static final LocalTime MORNING_CLOSE = LocalTime.of(11, 30);
    private static final LocalTime AFTERNOON_OPEN = LocalTime.of(13, 0);
    private static final LocalTime AFTERNOON_CLOSE = LocalTime.of(15, 0);

    @Value("${sim.enabled:true}")
    private boolean enabled;

    @Value("${sim.schedule.enabled:true}")
    private boolean scheduleEnabled;

    @Value("${sim.account-id:1}")
    private Long accountId;

    private final SimDecisionService decisionService;
    private final SimReportService reportService;

    public SimDecisionJob(SimDecisionService decisionService, SimReportService reportService) {
        this.decisionService = decisionService;
        this.reportService = reportService;
    }

    /** 每 30 分钟一轮（9-14 点之间触发，进入后再判精确时段） */
    @Scheduled(cron = "0 0/30 9-14 * * MON-FRI", zone = "Asia/Shanghai")
    public void tick() {
        if (!enabled || !scheduleEnabled) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        if (!inTradingSession(now.toLocalTime())) {
            log.debug("非交易时段（{}），跳过本轮决策", now.toLocalTime());
            return;
        }
        if (!TradingCalendar.isTradingDay(LocalDate.now())) {
            return;
        }
        try {
            SimDecisionService.RoundResult r = decisionService.runRound(accountId, true);
            if (r.ran()) {
                log.info("定时决策完成：扫描 {} 只，买 {} 卖 {} 不动 {}，耗时 {}ms",
                        r.scanned(), r.buyCount(), r.sellCount(), r.holdCount(), r.elapsedMs());
            } else {
                log.info("定时决策跳过：{}", r.skippedReason());
            }
        } catch (Exception ex) {
            log.error("定时决策异常：{}", ex.getMessage(), ex);
        }
    }

    /** 收盘后生成日报 15:10 */
    @Scheduled(cron = "0 10 15 * * MON-FRI", zone = "Asia/Shanghai")
    public void dailyReport() {
        if (!enabled) {
            return;
        }
        if (!TradingCalendar.isTradingDay(LocalDate.now())) {
            return;
        }
        try {
            reportService.generate(accountId, LocalDate.now());
            log.info("日报生成完成 date={}", LocalDate.now());
        } catch (Exception ex) {
            log.error("日报生成失败：{}", ex.getMessage(), ex);
        }
    }

    /** 盘前 9:00 预筛候选池并预热日 K 缓存，让开盘第一轮决策不用等选池和拉K线 */
    @Scheduled(cron = "0 0 9 * * MON-FRI", zone = "Asia/Shanghai")
    public void prewarmPool() {
        if (!enabled || !scheduleEnabled) {
            return;
        }
        if (!TradingCalendar.isTradingDay(LocalDate.now())) {
            return;
        }
        try {
            int size = decisionService.prewarmPool(accountId);
            log.info("盘前选池+K线预热完成：池 {} 只", size);
        } catch (Exception ex) {
            log.warn("盘前选池失败：{}", ex.getMessage());
        }
    }

    static boolean inTradingSession(LocalTime t) {
        boolean morning = !t.isBefore(MORNING_OPEN) && !t.isAfter(MORNING_CLOSE);
        boolean afternoon = !t.isBefore(AFTERNOON_OPEN) && !t.isAfter(AFTERNOON_CLOSE);
        return morning || afternoon;
    }
}
