package com.yan.stockreview.sim;

import com.yan.stockreview.dto.QuoteSnapshot;
import com.yan.stockreview.entity.SimAccount;
import com.yan.stockreview.entity.SimOrder;
import com.yan.stockreview.entity.SimPosition;
import com.yan.stockreview.entity.SimReport;
import com.yan.stockreview.repository.SimAccountRepository;
import com.yan.stockreview.repository.SimOrderRepository;
import com.yan.stockreview.repository.SimPositionRepository;
import com.yan.stockreview.repository.SimReportRepository;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 积存金每日报告。
 *
 * <p>股票日报回答「为什么没买」，积存金日报要回答两个更有意义的问题：
 * <b>账户相对金价跑赢还是跑输</b>、<b>点差吃掉了多少</b>。
 * 积存金的成本结构极简单（只有点差），所以报告不写套话，只写能对账的数字。
 *
 * <p>报告写进 {@code sim_report}（按 accountId 隔离），与股票报告同一张表但互不影响：
 * 股票账户的复盘页看不到积存金报告，反之亦然。
 */
@Service
public class SimGoldReportService {

    private static final Logger log = LoggerFactory.getLogger(SimGoldReportService.class);

    private final SimGoldService goldService;
    private final SimAccountRepository accountRepo;
    private final SimPositionRepository positionRepo;
    private final SimOrderRepository orderRepo;
    private final SimReportRepository reportRepo;

    public SimGoldReportService(SimGoldService goldService,
                                SimAccountRepository accountRepo,
                                SimPositionRepository positionRepo,
                                SimOrderRepository orderRepo,
                                SimReportRepository reportRepo) {
        this.goldService = goldService;
        this.accountRepo = accountRepo;
        this.positionRepo = positionRepo;
        this.orderRepo = orderRepo;
        this.reportRepo = reportRepo;
    }

    /** 生成（或覆盖）当天报告 */
    @Transactional
    public SimReport generate(LocalDate date) {
        return generate(goldService.accountId(), date);
    }

    @Transactional
    public SimReport generate(Long accountId, LocalDate date) {
        SimAccount account = accountRepo.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("积存金账户不存在"));
        SimPosition pos = positionRepo.findByAccountIdAndCode(accountId, AShareRules.GOLD_CODE).orElse(null);
        QuoteSnapshot q = goldService.quote();

        double grams = pos == null ? 0 : nz(pos.getShares());
        double costAmount = pos == null ? 0 : nz(pos.getCostAmount());
        double costPrice = pos == null ? 0 : nz(pos.getCostPrice());
        double quotePrice = q != null && q.price() != null && q.price() > 0 ? q.price() : 0;
        double price = quotePrice > 0 ? quotePrice : costPrice;
        double positionValue = round2(price * grams);
        double cash = round2(nz(account.getCash()));
        double totalAsset = round2(cash + positionValue);
        double initial = nz(account.getInitialCapital());

        List<SimReport> history = reportRepo.findByAccountIdOrderByReportDateAsc(accountId);
        double prevAsset = initial;
        Double prevGoldPrice = null;
        for (SimReport r : history) {
            if (r.getReportDate() != null && r.getReportDate().isBefore(date) && r.getTotalAsset() != null) {
                prevAsset = r.getTotalAsset();
                prevGoldPrice = r.getGoldPrice();
            }
        }
        double dayPnl = round2(totalAsset - prevAsset);

        List<SimOrder> orders = orderRepo.findByAccountIdAndTradeDateOrderByTradeTimeAsc(accountId, date);
        int buyCount = 0;
        int sellCount = 0;
        double buyGrams = 0;
        double sellGrams = 0;
        double spreadTotal = 0;
        double realized = 0;
        double tradedAmount = 0;
        List<String> actionLines = new ArrayList<>();
        for (SimOrder o : orders) {
            boolean buy = "BUY".equals(o.getDirection());
            if (buy) {
                buyCount++;
                buyGrams += nz(o.getShares());
            } else {
                sellCount++;
                sellGrams += nz(o.getShares());
            }
            spreadTotal += nz(o.getTotalFee());
            realized += nz(o.getRealizedPnl());
            tradedAmount += nz(o.getAmount());
            actionLines.add(String.format("%s %s 克 @%s，成交额 %s 元，点差成本 %s 元%s%s",
                    buy ? "买入" : "卖出", fmt(nz(o.getShares())), money(nz(o.getFillPrice())),
                    money(nz(o.getAmount())), money(nz(o.getTotalFee())),
                    o.getRealizedPnl() == null ? "" : "，已实现 " + signed(o.getRealizedPnl()) + " 元",
                    reasonSuffix(o.getNote())));
        }

        SimReport report = reportRepo.findByAccountIdAndReportDate(accountId, date).orElseGet(SimReport::new);
        report.setAccountId(accountId);
        report.setReportDate(date);
        report.setTotalAsset(totalAsset);
        report.setCash(cash);
        report.setPositionValue(positionValue);
        report.setDayPnl(dayPnl);
        report.setDayPnlPct(prevAsset > 0 ? round2(dayPnl / prevAsset * 100) : 0);
        report.setTotalReturnPct(initial > 0 ? round2((totalAsset / initial - 1) * 100) : 0);
        report.setBuyCount(buyCount);
        report.setSellCount(sellCount);
        report.setDecisionCount(null);
        report.setHoldCount(null);
        report.setRejectCount(null);
        report.setTotalFee(round2(spreadTotal));
        report.setRealizedPnl(round2(realized));
        report.setPositionCount(pos == null ? 0 : 1);
        report.setGoldPrice(price > 0 ? round2(price) : null);
        if (prevGoldPrice != null && prevGoldPrice > 0 && price > 0) {
            double goldPct = round2((price / prevGoldPrice - 1) * 100);
            report.setBenchmarkPct(goldPct);
            report.setExcessPct(round2(report.getDayPnlPct() - goldPct));
            report.setMarketNote(String.format("上海金 %s 元/克，较上次报告 %s%%（Au(T+D) 参考价）",
                    money(price), signed(goldPct)));
        } else {
            report.setBenchmarkPct(null);
            report.setExcessPct(null);
            report.setMarketNote(quotePrice > 0
                    ? "上海金 " + money(price) + " 元/克（建仓首份报告，暂无金价对比基准）"
                    : "暂无金价行情，持仓按成本价估值");
        }
        report.setSummary(buildSummary(date, cash, positionValue, totalAsset, initial, dayPnl,
                report.getDayPnlPct(), grams, costPrice, price, costAmount, actionLines,
                spreadTotal, tradedAmount, realized));
        report.setOutlook(buildOutlook(grams, cash, price));
        reportRepo.save(report);
        log.info("积存金日报已生成 account={} date={} 总资产={} 当日={}", accountId, date, totalAsset, dayPnl);
        return report;
    }

    private String buildSummary(LocalDate date, double cash, double positionValue, double totalAsset,
                                double initial, double dayPnl, double dayPnlPct, double grams,
                                double costPrice, double price, double costAmount, List<String> actionLines,
                                double spreadTotal, double tradedAmount, double realized) {
        StringBuilder s = new StringBuilder();
        s.append("【积存金】").append(date).append('\n');
        s.append("## 账户\n");
        s.append(String.format("- 总资产 %s 元 = 现金 %s + 黄金 %s 元%n", money(totalAsset), money(cash), money(positionValue)));
        s.append(String.format("- 当日 %s 元（%s%%），累计 %s%%（初始本金 %s 元）%n",
                signed(dayPnl), signed(dayPnlPct),
                signed(initial > 0 ? (totalAsset / initial - 1) * 100 : 0), money(initial)));
        s.append("## 今日操作\n");
        if (actionLines.isEmpty()) {
            s.append("- 今天没有成交。积存金不适合频繁进出，没操作本身就是一种操作。\n");
        } else {
            for (String line : actionLines) {
                s.append("- ").append(line).append('\n');
            }
        }
        s.append("## 持仓\n");
        if (grams <= 0) {
            s.append(String.format("- 当前空仓，全部是现金 %s 元。%n", money(cash)));
        } else {
            double floating = round2(positionValue - costAmount);
            s.append(String.format("- 持有 %s 克，成本 %s 元/克，现价 %s 元/克，浮动盈亏 %s 元%n",
                    fmt(grams), money(costPrice), money(price), signed(floating)));
            s.append(String.format("- 持仓市值占账户 %s%%%n",
                    totalAsset > 0 ? pct(positionValue / totalAsset * 100) : "0.00"));
        }
        s.append("## 成本\n");
        s.append(String.format("- 点差合计 %s 元，占当日成交额 %s%%%n", money(spreadTotal),
                tradedAmount > 0 ? pct(spreadTotal / tradedAmount * 100) : "0.00"));
        if (realized != 0) {
            s.append(String.format("- 当日已实现盈亏 %s 元（含买卖点差）%n", signed(realized)));
        }
        s.append("- 积存金没有佣金和印花税，成本只有银行点差；点差已含在成交价里，不额外扣现金。\n");
        return s.toString();
    }

    private String buildOutlook(double grams, double cash, double price) {
        StringBuilder s = new StringBuilder();
        s.append("- 交易时间：").append(goldService.sessionText()).append("；非交易时段不能成交。\n");
        s.append(String.format("- 当前持有 %s 克，可用现金 %s 元；按整克买入，最少 %s 克。%n",
                fmt(grams), money(cash), fmt(goldService.minGram())));
        if (price > 0) {
            s.append(String.format("- 参考金价 %s 元/克；一买一卖的点差约 %s%%（可改 sim.gold.spread-pct），来回一趟先亏这些。%n",
                    money(price), pct(goldService.spreadPct())));
        }
        s.append("- 积存金适合「攒克数」而不是做短线：频繁买卖的确定性损失是点差，收益却不确定。\n");
        return s.toString();
    }

    /** 手工下单时写的理由；默认的「手工下单」不是理由，不写进报告 */
    private static String reasonSuffix(String note) {
        if (note == null || note.isBlank() || "手工下单".equals(note.trim())) {
            return "";
        }
        String t = note.replace('\n', ' ').replace('\r', ' ').trim();
        if (t.length() > 80) {
            t = t.substring(0, 80) + "…";
        }
        return "，理由：" + t;
    }

    private static String money(double v) {        return String.format("%,.2f", v);
    }

    private static String signed(double v) {
        return String.format("%+,.2f", v);
    }

    private static String pct(double v) {
        return String.format("%.2f", v);
    }

    private static String fmt(double v) {
        return v == Math.floor(v) ? String.format("%.0f", v) : String.format("%.2f", v);
    }

    private static double nz(Double v) {
        return v == null ? 0 : v;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
