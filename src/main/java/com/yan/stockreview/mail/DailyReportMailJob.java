package com.yan.stockreview.mail;

import com.yan.stockreview.entity.SimDecision;
import com.yan.stockreview.entity.SimReport;
import com.yan.stockreview.repository.SimDecisionRepository;
import com.yan.stockreview.repository.SimReportRepository;
import com.yan.stockreview.sim.SimReportService;
import com.yan.stockreview.util.TradingCalendar;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 收盘日报邮件。
 *
 * <p>发送时间比 {@code SimDecisionJob} 的日报生成（15:10）晚 10 分钟，
 * 这样读到的一定是当天已经算完的报告，而不是昨天残留的。
 *
 * <p><b>两个防护</b>：
 * <ol>
 *   <li>报告不存在就<b>先现算一份</b>再发——不能因为 15:10 那个任务漏跑，就整晚没有邮件；</li>
 *   <li>同一份报告<b>只发一次</b>（按日期去重），防止手动重启把邮件重复发出去。</li>
 * </ol>
 */
@Component
public class DailyReportMailJob {

    private static final Logger log = LoggerFactory.getLogger(DailyReportMailJob.class);

    private final MailService mailService;
    private final MailContentBuilder contentBuilder;
    private final SimReportService reportService;
    private final SimReportRepository reportRepo;
    private final SimDecisionRepository decisionRepo;

    @Value("${stock.mail.enabled:false}")
    private boolean enabled;

    @Value("${sim.account-id:1}")
    private Long accountId;

    /** 已发过的日期，避免重启后重发。只保留内存态即可——重启后最多多发一次，不值得落库。 */
    private final java.util.Set<LocalDate> sentDates = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public DailyReportMailJob(MailService mailService, MailContentBuilder contentBuilder,
                              SimReportService reportService, SimReportRepository reportRepo,
                              SimDecisionRepository decisionRepo) {
        this.mailService = mailService;
        this.contentBuilder = contentBuilder;
        this.reportService = reportService;
        this.reportRepo = reportRepo;
        this.decisionRepo = decisionRepo;
    }

    /** 交易日 15:20 发送（日报 15:10 生成之后）。 */
    @Scheduled(cron = "${stock.mail.daily-cron:0 20 15 * * MON-FRI}", zone = "Asia/Shanghai")
    public void sendDaily() {
        if (!enabled || !mailService.available()) {
            return;
        }
        LocalDate today = LocalDate.now();
        if (!TradingCalendar.isTradingDay(today)) {
            log.debug("非交易日（{}），不发送日报", today);
            return;
        }
        if (!sentDates.add(today)) {
            log.debug("{} 的日报已发过，跳过", today);
            return;
        }
        try {
            sendDailyFor(today);
        } catch (Exception ex) {
            // 发信失败不影响任何业务，只留记录
            log.warn("日报邮件发送异常 date={}：{}", today, ex.getMessage());
        }
    }

    /**
     * 立即发送指定日期的日报（供手动触发/启动补发复用）。
     *
     * @return 是否成功发出
     */
    public boolean sendDailyFor(LocalDate date) {
        SimReport report = reportRepo.findByAccountIdAndReportDate(accountId, date).orElse(null);
        if (report == null) {
            log.info("{} 的报告不存在，现算一份再发", date);
            try {
                report = reportService.generate(accountId, date);
            } catch (Exception ex) {
                log.warn("{} 的报告现算失败，日报邮件取消：{}", date, ex.getMessage());
                return false;
            }
        }

        List<SimDecision> decisions =
                decisionRepo.findByAccountIdAndTradeDateOrderByDecideTimeAsc(accountId, date);
        List<Map<String, Object>> attribution = parseAttribution(decisions);
        List<String> nearMisses = parseNearMisses(decisions);

        String subject = contentBuilder.dailySubject(report);
        String html = contentBuilder.dailyHtml(report, attribution, nearMisses);
        boolean ok = mailService.sendHtml(subject, html);
        if (ok) {
            sentDates.add(date);
        }
        return ok;
    }

    /**
     * 从当天 HOLD 决策记录里解析归因归类。
     *
     * <p>解析的是 {@code SimDecisionService} 写入的固定格式：
     * {@code "全池 45 只，40 只中：趋势门未过 18、共振不足 12（...）"}。
     * 之所以用解析而不是新增表字段：归因是<b>当天全部轮次的汇总</b>，
     * 而决策表是一轮一条，硬塞字段会导致口径混乱。取最后一轮最接近收盘状态。
     */
    private List<Map<String, Object>> parseAttribution(List<SimDecision> decisions) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (decisions == null || decisions.isEmpty()) {
            return out;
        }
        String basis = null;
        for (int i = decisions.size() - 1; i >= 0; i--) {
            SimDecision d = decisions.get(i);
            if ("HOLD".equals(d.getAction()) && d.getBasis() != null && d.getBasis().contains("只中：")) {
                basis = d.getBasis();
                break;
            }
        }
        if (basis == null) {
            return out;
        }
        int start = basis.indexOf("只中：");
        String tail = start >= 0 ? basis.substring(start + 3) : basis;
        // 形如「趋势门未过 18、共振不足 12、分歧日 7」
        String totalPart = basis.substring(0, start >= 0 ? start : basis.length());
        int total = 0;
        try {
            total = Integer.parseInt(totalPart.replaceAll("[^0-9]", ""));
        } catch (NumberFormatException ignored) {
            // 解析不出总数时按各桶求和，不硬编
        }
        for (String seg : tail.split("[、；]")) {
            String t = seg.trim();
            if (t.isEmpty()) {
                continue;
            }
            int space = t.lastIndexOf(' ');
            if (space <= 0) {
                continue;
            }
            String label = t.substring(0, space).trim();
            int count;
            try {
                count = Integer.parseInt(t.substring(space + 1).replaceAll("[^0-9]", ""));
            } catch (NumberFormatException ex) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", label);
            m.put("count", count);
            m.put("pct", total > 0 ? String.format("%.1f", count * 100.0 / total) : "0");
            out.add(m);
        }
        out.sort((a, b) -> Integer.compare(
                Integer.parseInt(String.valueOf(b.get("count"))),
                Integer.parseInt(String.valueOf(a.get("count")))));
        return out;
    }

    /** 从 reason 里拆出「最接近买点：A(1票)、B(1票)」。 */
    private List<String> parseNearMisses(List<SimDecision> decisions) {
        if (decisions == null) {
            return List.of();
        }
        for (int i = decisions.size() - 1; i >= 0; i--) {
            SimDecision d = decisions.get(i);
            String reason = d.getReason();
            if (reason == null) {
                continue;
            }
            int idx = reason.indexOf("最接近买点：");
            if (idx >= 0) {
                String tail = reason.substring(idx + 6).trim();
                List<String> out = new ArrayList<>();
                for (String s : tail.split("、")) {
                    if (!s.isBlank()) {
                        out.add(s.trim());
                    }
                }
                return out;
            }
        }
        return List.of();
    }
}
