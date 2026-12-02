package com.yan.stockreview.mail;

import jakarta.annotation.PostConstruct;
import jakarta.mail.internet.MimeMessage;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

/**
 * 邮件发信（股票 / 积存金两条独立通道）。
 *
 * <p>三条设计原则，都是为了「通知系统不能反过来伤害主系统」：
 * <ol>
 *   <li><b>永不抛异常</b>：发信失败只记日志并返回 false。调用方（定时任务、业务逻辑）
 *       不需要 try-catch，也不会因为 SMTP 挂了导致日报生成失败或决策中断。</li>
 *   <li><b>开关优先</b>：{@code stock.mail.enabled=false} 时所有方法直接返回，
 *       连 {@link JavaMailSender} 都不会碰。本机只写代码不跑服务，必须能一键静默。</li>
 *   <li><b>配置缺失即静默</b>：没填收件人或用户名时打一条 WARN 后放弃，不反复报错。
 *       空配置不是错误，只是「还没配」。</li>
 * </ol>
 *
 * <p><b>两条通道</b>：股票（{@code stock.mail.*}）与积存金（{@code stock.mail.gold.*}）。
 * 积存金的开关/收件人留空时自动跟随股票配置，所以默认「配一次就能用两路」；
 * 想分开收（比如积存金发到另一个邮箱），只填 {@code stock.mail.gold.to} 即可，
 * 两边的邮件标题也各带各的前缀，不会混在一起。
 *
 * <p><b>为什么用 {@link ObjectProvider} 而不是直接注入 JavaMailSender</b>：
 * Spring Boot 的 MailSenderAutoConfiguration 只在 {@code spring.mail.host} 存在时才创建该 bean。
 * 而本机（只写代码、不发信）恰恰不配 host —— 直接构造器注入会导致「找不到 bean」启动失败。
 * 用 ObjectProvider 把它变成可选依赖，没有就当作「不可用」，启动照常。
 */
@Service
public class MailService {

    private static final Logger log = LoggerFactory.getLogger(MailService.class);

    private final ObjectProvider<JavaMailSender> senderProvider;

    @Value("${stock.mail.enabled:false}")
    private boolean enabled;

    @Value("${stock.mail.to:}")
    private String toConfig;

    /** 积存金通道开关；留空 = 跟随 stock.mail.enabled */
    @Value("${stock.mail.gold.enabled:}")
    private String goldEnabledConfig;

    /** 积存金收件人；留空 = 跟随 stock.mail.to */
    @Value("${stock.mail.gold.to:}")
    private String goldToConfig;

    @Value("${spring.mail.username:}")
    private String from;

    public MailService(ObjectProvider<JavaMailSender> senderProvider) {
        this.senderProvider = senderProvider;
    }

    /** 启动时检查一次配置完整性，把问题一次性说清楚，而不是等到发信时才报错 */
    @PostConstruct
    void checkConfig() {
        boolean stockOn = enabled;
        boolean goldOn = goldEnabled();
        if (!stockOn && !goldOn) {
            log.info("邮件通知未启用（stock.mail.enabled=false，积存金也未单独开启），不会发送任何邮件");
            return;
        }
        if (senderProvider.getIfAvailable() == null) {
            log.warn("邮件已开启但未配置 spring.mail.host，JavaMailSender 未创建，将跳过所有发信");
            return;
        }
        if (from == null || from.isBlank()) {
            log.warn("邮件已开启但 spring.mail.username 未设置，将跳过所有发信");
            return;
        }
        if (stockOn) {
            if (recipients().isEmpty()) {
                log.warn("股票邮件已开启但 stock.mail.to 未设置收件人，股票邮件不会发出");
            } else {
                log.info("股票邮件已启用：{} → {}", from, recipients());
            }
        }
        if (goldOn) {
            if (goldRecipients().isEmpty()) {
                log.warn("积存金邮件已开启但没有收件人（stock.mail.gold.to 与 stock.mail.to 均为空）");
            } else {
                log.info("积存金邮件已启用（独立通道）：{} → {}", from, goldRecipients());
            }
        }
    }

    /** 股票通道是否具备发信条件（开关 + 配置齐全 + sender 可用）。 */
    public boolean available() {
        return enabled && from != null && !from.isBlank() && !recipients().isEmpty()
                && senderProvider.getIfAvailable() != null;
    }

    /** 积存金通道是否启用（未单独配置时跟随股票开关） */
    public boolean goldEnabled() {
        if (goldEnabledConfig == null || goldEnabledConfig.isBlank()) {
            return enabled;
        }
        return Boolean.parseBoolean(goldEnabledConfig.trim());
    }

    /** 积存金通道是否具备发信条件 */
    public boolean goldAvailable() {
        return goldEnabled() && from != null && !from.isBlank() && !goldRecipients().isEmpty()
                && senderProvider.getIfAvailable() != null;
    }

    /**
     * 发一封股票通道的 HTML 邮件。
     *
     * @return true 表示已交给 SMTP；false 表示未发送（开关关闭/配置缺失/发送失败）
     */
    public boolean sendHtml(String subject, String html) {
        return doSend(subject, html, true, recipients(), "股票", available());
    }

    /** 纯文本邮件（股票通道）。 */
    public boolean sendText(String subject, String text) {
        return doSend(subject, text, false, recipients(), "股票", available());
    }

    /** 积存金通道 HTML 邮件（独立开关 + 独立收件人）。 */
    public boolean sendGoldHtml(String subject, String html) {
        return doSend(subject, html, true, goldRecipients(), "积存金", goldAvailable());
    }

    /** 积存金通道纯文本邮件。 */
    public boolean sendGoldText(String subject, String text) {
        return doSend(subject, text, false, goldRecipients(), "积存金", goldAvailable());
    }

    private boolean doSend(String subject, String body, boolean html, List<String> recipients,
                           String channel, boolean channelReady) {
        if (!channelReady) {
            log.debug("跳过发信（{}通道未启用或配置不全）：{}", channel, subject);
            return false;
        }
        JavaMailSender sender = senderProvider.getIfAvailable();
        if (sender == null) {
            return false;
        }
        try {
            MimeMessage message = sender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, false, "UTF-8");
            helper.setFrom(from);
            helper.setTo(recipients.toArray(new String[0]));
            helper.setSubject(subject);
            helper.setText(body == null ? "" : body, html);
            sender.send(message);
            log.info("{}邮件已发送：{}", channel, subject);
            return true;
        } catch (Exception ex) {
            // 只记摘要 + 异常类型：完整堆栈对「授权码错了」这类问题没有额外信息量
            log.warn("{}邮件发送失败（{}）：{} — {}", channel, subject, ex.getClass().getSimpleName(), ex.getMessage());
            return false;
        }
    }

    private List<String> recipients() {
        return parse(toConfig);
    }

    /** 积存金收件人：没单独配就沿用股票收件人 */
    private List<String> goldRecipients() {
        List<String> own = parse(goldToConfig);
        return own.isEmpty() ? recipients() : own;
    }

    private static List<String> parse(String config) {
        List<String> list = new ArrayList<>();
        if (config == null || config.isBlank()) {
            return list;
        }
        for (String part : config.split(",")) {
            String s = part.trim();
            if (!s.isEmpty()) {
                list.add(s);
            }
        }
        return list;
    }
}
