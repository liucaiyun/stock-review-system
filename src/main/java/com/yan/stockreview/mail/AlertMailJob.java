package com.yan.stockreview.mail;

import com.yan.stockreview.entity.SimDecision;
import com.yan.stockreview.entity.SimOrder;
import com.yan.stockreview.repository.SimDecisionRepository;
import com.yan.stockreview.repository.SimOrderRepository;
import com.yan.stockreview.sim.SimOrderFilledEvent;
import com.yan.stockreview.util.TradingCalendar;
import jakarta.annotation.PreDestroy;
import java.time.LocalDate;
import java.time.LocalDateTime;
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
 * 模拟盘成交通知：策略真的下单后立刻发一封。
 *
 * <p><b>只管成交，不管破线</b>。破线提醒留在系统的顶部横幅里（每 60 秒轮询一次），
 * 因为它是「需要你处理」的事，而不是「策略做了什么」的事。
 * 邮件只承载后者：策略在这个时刻做了什么决定、成交了什么。
 *
 * <p>去重按 {@code orderId}——同一笔订单只播报一次，重启后最多重复一次，可接受。
 */
@Component
public class AlertMailJob {

    private static final Logger log = LoggerFactory.getLogger(AlertMailJob.class);

    private final MailService mailService;
    private final MailContentBuilder contentBuilder;
    private final SimOrderRepository orderRepo;
    private final SimDecisionRepository decisionRepo;

    @Value("${stock.mail.enabled:false}")
    private boolean enabled;

    @Value("${sim.account-id:1}")
    private Long accountId;

    /** 已播报过的订单 id */
    private final Set<Long> sentOrderIds = ConcurrentHashMap.newKeySet();

    /**
     * 成交后合并窗口（秒），可用 {@code stock.mail.notify-delay-seconds} 调整。
     *
     * <p>同一轮决策可能连买几只，隔几十毫秒一笔；要是每笔都发一封，收件箱会被刷屏。
     * 等几秒把这一轮的成交合成一封——既不用等下一个 30 分钟轮询，也不会一笔一封。
     */
    @Value("${stock.mail.notify-delay-seconds:5}")
    private long notifyDelaySeconds;

    private final ScheduledExecutorService notifier = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sim-trade-mail");
        t.setDaemon(true);
        return t;
    });

    /** 是否已有一次待执行的立即检查（合并窗口内的多笔成交共用一次） */
    private final AtomicBoolean notifyPending = new AtomicBoolean(false);

    private volatile LocalDate fingerprintDate = LocalDate.now();

    public AlertMailJob(MailService mailService, MailContentBuilder contentBuilder,
                        SimOrderRepository orderRepo, SimDecisionRepository decisionRepo) {
        this.mailService = mailService;
        this.contentBuilder = contentBuilder;
        this.orderRepo = orderRepo;
        this.decisionRepo = decisionRepo;
    }

    /**
     * 成交事件 → 5 秒后立即检查并发信（同一窗口内的多笔合并成一封）。
     *
     * <p>为什么用事件而不是把发信写进撮合服务：撮合只该管交易，通知失败不能影响成交；
     * 反过来，通知也不该因为撮合事务的边界而被绑定。事件是两者之间唯一需要的耦合。
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onOrderFilled(SimOrderFilledEvent event) {
        if (event == null || !enabled || !mailService.available()) {
            return;
        }
        if (event.accountId() != null && accountId != null && !accountId.equals(event.accountId())) {
            return;
        }
        if (!notifyPending.compareAndSet(false, true)) {
            return;
        }
        notifier.schedule(() -> {
            notifyPending.set(false);
            try {
                checkAlertsNow();
            } catch (Exception ex) {
                log.warn("成交后立即发信失败：{}", ex.getMessage());
            }
        }, Math.max(0, notifyDelaySeconds), TimeUnit.SECONDS);
    }

    @PreDestroy
    void shutdownNotifier() {
        notifier.shutdownNow();
    }

    /**
     * 每 N 分钟检查一次是否有新成交（默认 30 分钟）。
     *
     * <p>成交后已有事件驱动的立即发信，这个轮询现在只是<b>兜底</b>：
     * 进程重启丢了内存去重、或事件没送达时，最多 30 分钟内仍会补上。
     *
     * <p>只在交易日 9:25–15:05 检查：非交易时段不可能有新成交。
     */
    @Scheduled(fixedDelayString = "${stock.mail.alert-interval-minutes:30}000",
            initialDelayString = "60000")
    public void checkAlerts() {
        if (!enabled || !mailService.available()) {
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
        LocalDateTime now = LocalDateTime.now();
        int hour = now.getHour();
        int minute = now.getMinute();
        boolean inWindow = (hour == 9 && minute >= 25) || (hour >= 10 && hour < 15)
                || (hour == 15 && minute <= 5);
        if (!inWindow) {
            return;
        }
        try {
            checkSimOrders();
        } catch (Exception ex) {
            log.warn("成交通知检查失败：{}", ex.getMessage());
        }
    }

    /**
     * 强制检查一次（跳过交易时段与开关判断，供手动验证）。
     *
     * <p>定时路径有一堆前置条件（交易日、时段），手动验证时不该被这些拦住，
     * 否则想测一次要等到明天开盘。
     */
    public void checkAlertsNow() {
        LocalDate today = LocalDate.now();
        if (!today.equals(fingerprintDate)) {
            sentOrderIds.clear();
            fingerprintDate = today;
        }
        try {
            checkSimOrders();
        } catch (Exception ex) {
            log.warn("手动成交通知检查失败：{}", ex.getMessage());
        }
    }

    /** 模拟盘买入/卖出 → 立即发一封 */
    private void checkSimOrders() {
        List<SimOrder> orders = orderRepo.findByAccountIdAndTradeDateOrderByTradeTimeAsc(
                accountId, LocalDate.now());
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
            lines.add(String.format("%s %s %s %.0f 股 @%.3f，金额 %.2f 元%s",
                    buy ? "买入" : "卖出", o.getCode(), o.getName() == null ? "" : o.getName(),
                    nz(o.getShares()), nz(o.getFillPrice()), nz(o.getAmount()),
                    o.getRealizedPnl() != null
                            ? String.format("，已实现 %+.2f 元", o.getRealizedPnl()) : ""));
            // 光有成交数字，隔两天就只剩「我买过它」；把当时的依据带上，才能复盘「这个理由后来成立了吗」
            String why = reasonLine(o, findDecision(o));
            if (why != null) {
                lines.add(why);
            }
            String position = positionLine(o);
            if (position != null) {
                lines.add(position);
            }
        }
        if (lines.isEmpty()) {
            return;
        }
        String title = "【模拟盘成交】" + fresh.size() + " 笔";
        boolean ok = mailService.sendHtml(title, contentBuilder.tradeHtml(title, lines));
        if (ok) {
            sentOrderIds.addAll(fresh);
            log.info("成交通知邮件已发送：{} 笔", fresh.size());
        }
    }

    private SimDecision findDecision(SimOrder order) {
        if (order.getDecisionId() == null) {
            return null;
        }
        try {
            return decisionRepo.findById(order.getDecisionId()).orElse(null);
        } catch (Exception ex) {
            // 决策记录查不到不能拦住成交通知本身
            log.debug("订单 {} 的决策记录读取失败：{}", order.getId(), ex.getMessage());
            return null;
        }
    }

    /**
     * 「为什么买/卖」压缩成一行。
     *
     * <p>三种来源分开标注，避免把手工操作说成策略判断：
     * <ul>
     *   <li>AI 决策：引擎 + AI 给的理由，再补规则面；</li>
     *   <li>规则决策：规则信号 + 共振/趋势门说明（或持仓风控原因）；</li>
     *   <li>手工下单：订单备注（用户自己写的理由）。</li>
     * </ul>
     */
    static String reasonLine(SimOrder order, SimDecision decision) {
        if (decision != null) {
            String engine = "AI".equals(decision.getEngine()) ? "AI 判断" : "规则信号";
            String reason = trim(decision.getReason(), 140);
            String basis = trim(decision.getBasis(), 90);
            StringBuilder sb = new StringBuilder("依据（").append(engine).append("）：");
            String main = reason == null || reason.isBlank() ? basis : reason;
            if (main == null || main.isBlank()) {
                return null;
            }
            sb.append(main);
            if (reason != null && !reason.isBlank() && basis != null && !basis.isBlank()
                    && !reason.contains(basis)) {
                sb.append("｜").append(basis);
            }
            return sb.toString();
        }
        String note = order.getNote();
        if (note != null && !note.isBlank() && !"手工下单".equals(note.trim())) {
            return "理由（手工）：" + trim(note, 100);
        }
        return null;
    }

    /**
     * 成交后的仓位快照，一行说清「这笔之后，它占了我多少钱」。
     *
     * <p>老订单没有快照（字段为 null）时返回 null——不按现价补算，
     * 否则邮件会给出一个假的「当时」。
     */
    static String positionLine(SimOrder order) {
        if (order.getCashAfter() == null) {
            return null;
        }
        double cash = nz(order.getCashAfter());
        double totalAsset = nz(order.getTotalAssetAfter());
        double codeValue = nz(order.getCodeValueAfter());
        StringBuilder sb = new StringBuilder("成交后：");
        if (codeValue > 0) {
            sb.append(String.format("%s 市值 %.2f 元，占总资产 %.1f%%；",
                    order.getCode(), codeValue, nz(order.getCodePctAfter())));
        } else {
            sb.append(String.format("%s 已清仓；", order.getCode()));
        }
        sb.append(String.format("账户总仓位 %.1f%%，可用现金 %.2f 元", nz(order.getPositionPctAfter()), cash));
        if (totalAsset > 0) {
            sb.append(String.format("（现金占总资产 %.1f%%）", cash / totalAsset * 100));
        }
        return sb.toString();
    }

    private static String trim(String s, int max) {
        if (s == null) {
            return null;
        }
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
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
