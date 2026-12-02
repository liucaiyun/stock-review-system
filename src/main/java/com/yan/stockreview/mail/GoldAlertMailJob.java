package com.yan.stockreview.mail;

import com.yan.stockreview.entity.SimOrder;
import com.yan.stockreview.repository.SimOrderRepository;
import com.yan.stockreview.sim.SimGoldService;
import com.yan.stockreview.sim.SimOrderFilledEvent;
import com.yan.stockreview.util.TradingCalendar;
import jakarta.annotation.PreDestroy;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 积存金成交通知（独立邮件通道）。
 *
 * <p>与股票的 {@link AlertMailJob} 完全分开：不同账户、不同收件人配置、不同标题前缀、
 * 不同检查间隔。股票成交不会混进积存金邮件，反之亦然。
 *
 * <p>检查窗口按银行积存金交易时段（9:10–22:30，多留 5 分钟给成交落库），
 * 非交易时段不可能有新成交，不必空跑。
 *
 * <p>去重按 {@code orderId}——同一笔只播报一次，重启后最多重复一次，可接受。
 */
@Component
public class GoldAlertMailJob {

    private static final Logger log = LoggerFactory.getLogger(GoldAlertMailJob.class);

    private final MailService mailService;
    private final MailContentBuilder contentBuilder;
    private final SimGoldService goldService;
    private final SimOrderRepository orderRepo;

    /** 已播报过的积存金订单 id */
    private final Set<Long> sentOrderIds = ConcurrentHashMap.newKeySet();

    /** 成交后合并窗口（秒），同 {@code stock.mail.notify-delay-seconds} */
    @Value("${stock.mail.notify-delay-seconds:5}")
    private long notifyDelaySeconds;

    private final ScheduledExecutorService notifier = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "gold-trade-mail");
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean notifyPending = new AtomicBoolean(false);

    private volatile LocalDate fingerprintDate = LocalDate.now();

    public GoldAlertMailJob(MailService mailService, MailContentBuilder contentBuilder,
                            SimGoldService goldService, SimOrderRepository orderRepo) {
        this.mailService = mailService;
        this.contentBuilder = contentBuilder;
        this.goldService = goldService;
        this.orderRepo = orderRepo;
    }

    /**
     * 积存金成交事件 → 5 秒后立即检查并发信。
     *
     * <p>积存金只有手工操作，用户按下提交后就在等这封邮件；靠 10 分钟轮询，
     * 会让人以为是 SMTP 卡了。定时轮询保留为兜底。
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onOrderFilled(SimOrderFilledEvent event) {
        if (event == null || !goldService.enabled() || !mailService.goldAvailable()) {
            return;
        }
        if (event.accountId() != null) {
            Long goldAccountId;
            try {
                goldAccountId = goldService.accountId();
            } catch (Exception ex) {
                return;
            }
            if (!event.accountId().equals(goldAccountId)) {
                return;
            }
        }
        if (!notifyPending.compareAndSet(false, true)) {
            return;
        }
        notifier.schedule(() -> {
            notifyPending.set(false);
            try {
                checkAlertsNow();
            } catch (Exception ex) {
                log.warn("积存金成交后立即发信失败：{}", ex.getMessage());
            }
        }, Math.max(0, notifyDelaySeconds), TimeUnit.SECONDS);
    }

    @PreDestroy
    void shutdownNotifier() {
        notifier.shutdownNow();
    }

    /**
     * 每 N 分钟检查一次（默认 10 分钟；积存金是 T+0，比股票更可能有盘中操作）。
     *
     * <p>成交后已由事件立即发信，这个轮询只作兜底（进程重启丢去重、事件未送达）。
     */
    @Scheduled(fixedDelayString = "${stock.mail.gold.alert-interval-minutes:10}000",
            initialDelayString = "75000")
    public void checkAlerts() {
        if (!mailService.goldAvailable() || !goldService.enabled()) {
            return;
        }
        LocalDate today = LocalDate.now();
        if (!today.equals(fingerprintDate)) {
            sentOrderIds.clear();
            fingerprintDate = today;
        }
        if (!TradingCalendar.isTradingDay(today)) {
            return;
        }
        LocalTime now = LocalDateTime.now().toLocalTime();
        if (now.isBefore(LocalTime.of(9, 10)) || now.isAfter(LocalTime.of(22, 35))) {
            return;
        }
        try {
            checkGoldOrders();
        } catch (Exception ex) {
            log.warn("积存金成交通知检查失败：{}", ex.getMessage());
        }
    }

    /**
     * 强制检查一次（跳过交易时段限制，供手动验证）。
     */
    public void checkAlertsNow() {
        if (!goldService.enabled()) {
            return;
        }
        LocalDate today = LocalDate.now();
        if (!today.equals(fingerprintDate)) {
            sentOrderIds.clear();
            fingerprintDate = today;
        }
        try {
            checkGoldOrders();
        } catch (Exception ex) {
            log.warn("手动积存金成交通知检查失败：{}", ex.getMessage());
        }
    }

    private void checkGoldOrders() {
        Long accountId = goldService.accountId();
        List<SimOrder> orders = orderRepo
                .findByAccountIdAndTradeDateOrderByTradeTimeAsc(accountId, LocalDate.now());
        if (orders.isEmpty()) {
            return;
        }
        List<Long> fresh = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        for (SimOrder o : orders) {
            if (o.getId() == null || sentOrderIds.contains(o.getId())) {
                continue;
            }
            fresh.add(o.getId());
            boolean buy = "BUY".equals(o.getDirection());
            lines.add(String.format("%s %s 克 @%.2f 元/克，成交额 %.2f 元，点差成本 %.2f 元%s%s",
                    buy ? "买入" : "赎回", fmt(nz(o.getShares())), nz(o.getFillPrice()),
                    nz(o.getAmount()), nz(o.getTotalFee()),
                    o.getRealizedPnl() != null
                            ? String.format("，已实现 %+.2f 元", o.getRealizedPnl()) : "",
                    reason(o)));
            String position = positionLine(o);
            if (position != null) {
                lines.add(position);
            }
        }
        if (lines.isEmpty()) {
            return;
        }
        String title = "【积存金成交】" + fresh.size() + " 笔";
        boolean ok = mailService.sendGoldHtml(title, contentBuilder.goldTradeHtml(title, lines));
        if (ok) {
            sentOrderIds.addAll(fresh);
            log.info("积存金成交通知邮件已发送：{} 笔", fresh.size());
        }
    }

    /** 订单备注（用户手写的买/卖理由）；默认的「手工下单」不是理由，不展示 */
    static String reason(SimOrder o) {
        String note = o.getNote();
        if (note == null || note.isBlank() || "手工下单".equals(note.trim())) {
            return "";
        }
        String t = note.replace('\n', ' ').replace('\r', ' ').trim();
        if (t.length() > 80) {
            t = t.substring(0, 80) + "…";
        }
        return "，理由：" + t;
    }

    /** 成交后的仓位快照（积存金只有一个标的，占比即总仓位）；老订单没有快照则不显示 */
    static String positionLine(SimOrder o) {
        if (o.getCashAfter() == null) {
            return null;
        }
        return String.format("成交后：黄金市值 %.2f 元，占总资产 %.2f%%；可用现金 %.2f 元",
                nz(o.getCodeValueAfter()), nz(o.getCodePctAfter()), nz(o.getCashAfter()));
    }

    private static String fmt(Double v) {
        return v == null ? "0" : String.format("%.0f", v);
    }

    private static double nz(Double v) {
        return v == null ? 0 : v;
    }

    /** 供手动触发/测试：清空去重记录 */
    public void resetDedup() {
        sentOrderIds.clear();
    }

    /** 已播报的订单数（诊断用） */
    public int sentCount() {
        return sentOrderIds.size();
    }
}
