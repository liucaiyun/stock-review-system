package com.yan.stockreview.mail;

import com.yan.stockreview.entity.SimOrder;
import com.yan.stockreview.entity.SimReport;
import com.yan.stockreview.repository.SimOrderRepository;
import com.yan.stockreview.repository.SimReportRepository;
import com.yan.stockreview.sim.SimGoldReportService;
import com.yan.stockreview.sim.SimGoldService;
import com.yan.stockreview.util.TradingCalendar;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 积存金收盘日报（独立邮件通道）。
 *
 * <p>发送时间定在 22:35——银行积存金 22:30 才收盘，比股票（15:00）晚得多。
 * 如果在 15:20 就发，会把下午和夜盘的金价波动全部漏掉，那样的日报没有意义。
 *
 * <p>与股票日报完全分开：独立开关（{@code stock.mail.gold.enabled}）、
 * 独立收件人（{@code stock.mail.gold.to}）、独立标题前缀 {@code 【积存金】}。
 *
 * <p>去重按日期：同一份报告只发一次，重启后最多重复一次。
 */
@Component
public class GoldDailyMailJob {

    private static final Logger log = LoggerFactory.getLogger(GoldDailyMailJob.class);

    private final MailService mailService;
    private final MailContentBuilder contentBuilder;
    private final SimGoldService goldService;
    private final SimGoldReportService reportService;
    private final SimReportRepository reportRepo;
    private final SimOrderRepository orderRepo;

    /** 已发过的日期，避免重启后重发 */
    private final Set<LocalDate> sentDates = ConcurrentHashMap.newKeySet();

    public GoldDailyMailJob(MailService mailService, MailContentBuilder contentBuilder,
                            SimGoldService goldService, SimGoldReportService reportService,
                            SimReportRepository reportRepo, SimOrderRepository orderRepo) {
        this.mailService = mailService;
        this.contentBuilder = contentBuilder;
        this.goldService = goldService;
        this.reportService = reportService;
        this.reportRepo = reportRepo;
        this.orderRepo = orderRepo;
    }

    /** 交易日 22:35 发送（积存金 22:30 收盘后）。 */
    @Scheduled(cron = "${stock.mail.gold.daily-cron:0 35 22 * * MON-FRI}", zone = "Asia/Shanghai")
    public void sendDaily() {
        if (!mailService.goldAvailable() || !goldService.enabled()) {
            return;
        }
        LocalDate today = LocalDate.now();
        if (!TradingCalendar.isTradingDay(today)) {
            log.debug("非交易日（{}），不发送积存金日报", today);
            return;
        }
        if (!sentDates.add(today)) {
            log.debug("{} 的积存金日报已发过，跳过", today);
            return;
        }
        try {
            sendDailyFor(today);
        } catch (Exception ex) {
            log.warn("积存金日报发送异常 date={}：{}", today, ex.getMessage());
        }
    }

    /**
     * 立即发送指定日期的积存金日报（供手动触发/补发复用）。
     *
     * <p>当天的报告会强制重算：邮件 22:35 才发，15:00 生成的报告已过时。
     *
     * @return 是否成功发出
     */
    public boolean sendDailyFor(LocalDate date) {
        Long accountId = goldService.accountId();
        SimReport report;
        if (date.equals(LocalDate.now())) {
            report = reportService.generate(accountId, date);
        } else {
            SimReport existing = reportRepo.findByAccountIdAndReportDate(accountId, date).orElse(null);
            if (existing == null) {
                log.info("{} 的积存金报告不存在，现算一份再发", date);
                report = reportService.generate(accountId, date);
            } else {
                report = existing;
            }
        }
        List<String> actions = actionLines(
                orderRepo.findByAccountIdAndTradeDateOrderByTradeTimeAsc(accountId, date));
        String subject = contentBuilder.goldDailySubject(report);
        String html = contentBuilder.goldDailyHtml(report, actions);
        boolean ok = mailService.sendGoldHtml(subject, html);
        if (ok) {
            sentDates.add(date);
        }
        return ok;
    }

    private List<String> actionLines(List<SimOrder> orders) {
        List<String> lines = new ArrayList<>();
        for (SimOrder o : orders) {
            boolean buy = "BUY".equals(o.getDirection());
            lines.add(String.format("%s %s 克 @%.2f 元/克，成交额 %.2f 元，点差成本 %.2f 元%s%s",
                    buy ? "买入" : "赎回", fmt(nz(o.getShares())), nz(o.getFillPrice()),
                    nz(o.getAmount()), nz(o.getTotalFee()),
                    o.getRealizedPnl() == null
                            ? "" : String.format("，已实现 %+.2f 元", o.getRealizedPnl()),
                    GoldAlertMailJob.reason(o)));
        }
        return lines;
    }

    private static String fmt(Double v) {
        return v == null ? "0" : String.format("%.0f", v);
    }

    private static double nz(Double v) {
        return v == null ? 0 : v;
    }
}
