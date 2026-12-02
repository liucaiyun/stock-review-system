package com.yan.stockreview.mail;

import com.yan.stockreview.sim.SimGoldService;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 邮件功能的手动入口。
 *
 * <p>为什么必须有：定时任务只能在 15:20 验证，配错一次要等一天才知道。
 * 有了这几个接口，配完授权码可以立刻发一封测试信，马上确认 SMTP 通不通。
 *
 * <p>安全说明：这些接口只在本机（127.0.0.1）可达——{@code server.address} 已绑定回环地址，
 * 局域网访问不到。即便如此，接口也不返回任何配置细节（授权码、邮箱地址一律不回显）。
 */
@RestController
@RequestMapping("/api/mail")
public class MailController {

    private final MailService mailService;
    private final DailyReportMailJob dailyJob;
    private final AlertMailJob alertJob;
    private final GoldDailyMailJob goldDailyJob;
    private final GoldAlertMailJob goldAlertJob;
    private final SimGoldService goldService;

    public MailController(MailService mailService, DailyReportMailJob dailyJob,
                          AlertMailJob alertJob, GoldDailyMailJob goldDailyJob,
                          GoldAlertMailJob goldAlertJob,
                          SimGoldService goldService) {
        this.mailService = mailService;
        this.dailyJob = dailyJob;
        this.alertJob = alertJob;
        this.goldDailyJob = goldDailyJob;
        this.goldAlertJob = goldAlertJob;
        this.goldService = goldService;
    }

    /** 配置自检：是否具备发信条件（不回显任何敏感信息） */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", mailService.available());
        out.put("goldAvailable", mailService.goldAvailable());
        out.put("hint", mailService.available()
                ? "可以发信。用 POST /api/mail/test 验证 SMTP 连通性。"
                : "不可发信。检查 stock.mail.enabled=true、MAIL_USERNAME、MAIL_PASSWORD、MAIL_TO 四项。");
        out.put("goldHint", mailService.goldAvailable()
                ? "积存金通道可以发信。用 POST /api/mail/gold/test 验证。"
                : "积存金通道未就绪：设 stock.mail.gold.enabled=true（留空则跟随股票开关），"
                  + "收件人可用 stock.mail.gold.to 单独指定，留空则沿用 stock.mail.to。");
        return out;
    }

    /** 发一封测试邮件：验证授权码与网络，最快的确诊手段 */
    @PostMapping("/test")
    public Map<String, Object> test() {
        Map<String, Object> out = new LinkedHashMap<>();
        String title = "【测试】股票复盘系统邮件通道";
        String body = "<div style=\"font-family:sans-serif;padding:16px;\">"
                + "<p>如果你看到这封信，说明 SMTP 配置正确。</p>"
                + "<p style=\"color:#8a93a3;font-size:13px;\">发送时间："
                + java.time.LocalDateTime.now().withNano(0) + "</p></div>";
        boolean ok = mailService.sendHtml(title, body);
        out.put("sent", ok);
        // 未启用 ≠ 配置错误 ≠ 网络失败，三种情况给三种提示，
        // 否则用户会照着「授权码错」去改一个根本没配置的授权码。
        out.put("message", ok
                ? "已发送，请查收（QQ 邮箱可能进垃圾箱，记得把发件人加白名单）"
                : (mailService.available()
                        ? "已尝试发送但失败，看 logs/app.log（授权码错 / 587 端口被拦 / 收件人无效）"
                        : "未发送：邮件功能未启用或配置不全。先设 stock.mail.enabled=true，"
                          + "再配 MAIL_USERNAME / MAIL_PASSWORD / MAIL_TO 三项"));
        return out;
    }

    /** 手动补发某天的日报（默认今天）。用于验证邮件排版，或补上漏发的一天。 */
    @PostMapping("/daily")
    public Map<String, Object> daily(
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        LocalDate target = date == null ? LocalDate.now() : date;
        Map<String, Object> out = new LinkedHashMap<>();
        boolean ok = dailyJob.sendDailyFor(target);
        out.put("date", target);
        out.put("sent", ok);
        out.put("message", ok ? "日报已发送" : "未发送：检查邮件配置，或该日没有模拟盘数据");
        return out;
    }

    /** 清空去重记录，让下一次检查重新判定（调试用） */
    @PostMapping("/reset-alert-dedup")
    public Map<String, Object> resetDedup() {
        int before = alertJob.sentCount();
        alertJob.resetDedup();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cleared", before);
        out.put("message", "已清空 " + before + " 条成交去重记录，下次检查会重新判定");
        return out;
    }

    /**
     * 立即执行一次成交通知检查（忽略交易时段限制）。
     *
     * <p>为什么需要：定时检查只在交易日 9:25–15:05 跑，
     * 想验证「成交邮件能不能发出」就得等到明天开盘——排查成本太高。
     */
    @PostMapping("/check-alerts")
    public Map<String, Object> checkAlertsNow() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!mailService.available()) {
            out.put("sent", 0);
            out.put("message", "邮件未启用或配置不全，无法检查");
            return out;
        }
        int before = alertJob.sentCount();
        alertJob.checkAlertsNow();
        int after = alertJob.sentCount();
        out.put("newOrders", after - before);
        out.put("sent", after > before ? 1 : 0);
        out.put("message", after > before
                ? "发现 " + (after - before) + " 笔新成交，邮件已发送"
                : "今天没有新的成交（或都已播报过；可先调 reset-alert-dedup 再试）");
        return out;
    }

    // ==================== 积存金（独立通道） ====================

    /** 积存金通道自检 */
    @GetMapping("/gold/status")
    public Map<String, Object> goldStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", mailService.goldAvailable());
        out.put("enabled", mailService.goldEnabled());
        out.put("hint", mailService.goldAvailable()
                ? "积存金通道可以发信。用 POST /api/mail/gold/test 验证 SMTP 连通性。"
                : "不可发信。设 stock.mail.gold.enabled=true（留空跟随股票开关），"
                  + "收件人优先用 stock.mail.gold.to，留空则用 stock.mail.to。");
        return out;
    }

    /** 积存金测试邮件 */
    @PostMapping("/gold/test")
    public Map<String, Object> goldTest() {
        Map<String, Object> out = new LinkedHashMap<>();
        String title = "【积存金·测试】独立邮件通道";
        String body = "<div style=\"font-family:sans-serif;padding:16px;border-left:3px solid #b06b00;\">"
                + "<p>如果你看到这封信，说明<b>积存金独立邮件通道</b>配置正确。</p>"
                + "<p style=\"color:#8a93a3;font-size:13px;\">它和股票盘的邮件是两条通道："
                + "标题前缀为「【积存金】」，收件人可用 stock.mail.gold.to 单独指定。</p>"
                + "<p style=\"color:#8a93a3;font-size:13px;\">发送时间："
                + java.time.LocalDateTime.now().withNano(0) + "</p></div>";
        boolean ok = mailService.sendGoldHtml(title, body);
        out.put("sent", ok);
        out.put("message", ok
                ? "已发送，请查收（QQ 邮箱可能进垃圾箱）"
                : (mailService.goldAvailable()
                        ? "已尝试发送但失败，看 logs/app.log"
                        : "未发送：积存金邮件通道未启用或配置不全"));
        return out;
    }

    /** 手动补发某天的积存金日报（默认今天） */
    @PostMapping("/gold/daily")
    public Map<String, Object> goldDaily(
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        LocalDate target = date == null ? LocalDate.now() : date;
        Map<String, Object> out = new LinkedHashMap<>();
        if (!goldService.enabled()) {
            out.put("date", target);
            out.put("sent", false);
            out.put("message", "积存金模拟盘未启用（sim.gold.enabled=false）");
            return out;
        }
        boolean ok = goldDailyJob.sendDailyFor(target);
        out.put("date", target);
        out.put("sent", ok);
        out.put("message", ok ? "积存金日报已发送" : "未发送：检查积存金邮件配置，或该日没有数据");
        return out;
    }

    /** 立即检查一次积存金成交（忽略交易时段限制） */
    @PostMapping("/gold/check-alerts")
    public Map<String, Object> goldCheckAlertsNow() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!mailService.goldAvailable()) {
            out.put("sent", 0);
            out.put("message", "积存金邮件未启用或配置不全，无法检查");
            return out;
        }
        int before = goldAlertJob.sentCount();
        goldAlertJob.checkAlertsNow();
        int after = goldAlertJob.sentCount();
        out.put("newOrders", after - before);
        out.put("sent", after > before ? 1 : 0);
        out.put("message", after > before
                ? "发现 " + (after - before) + " 笔积存金新成交，邮件已发送"
                : "今天没有新的积存金成交（或都已播报过；可先调 gold/reset-alert-dedup 再试）");
        return out;
    }

    /** 清空积存金成交去重记录 */
    @PostMapping("/gold/reset-alert-dedup")
    public Map<String, Object> goldResetDedup() {
        int before = goldAlertJob.sentCount();
        goldAlertJob.resetDedup();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cleared", before);
        out.put("message", "已清空 " + before + " 条积存金成交去重记录");
        return out;
    }
}
