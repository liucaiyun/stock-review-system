package com.yan.stockreview.sim;

import com.yan.stockreview.dto.QuoteSnapshot;
import com.yan.stockreview.entity.SimAccount;
import com.yan.stockreview.entity.SimDecision;
import com.yan.stockreview.entity.SimOrder;
import com.yan.stockreview.entity.SimPosition;
import com.yan.stockreview.entity.SimReport;
import com.yan.stockreview.market.QuoteClient;
import com.yan.stockreview.repository.SimAccountRepository;
import com.yan.stockreview.repository.SimDecisionRepository;
import com.yan.stockreview.repository.SimOrderRepository;
import com.yan.stockreview.repository.SimPositionRepository;
import com.yan.stockreview.repository.SimReportRepository;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 每日复盘报告生成。
 *
 * <p>报告的价值不在「今天赚了多少」，而在<b>把当天的行为摊开来看</b>：
 * 决策了几次、几次选择不操作、手续费吃掉多少、纪律有没有被执行。
 * 这些数字合起来才能回答一个问题——「这套打法今天到底是在赚钱，还是在瞎忙」。
 *
 * <p>特意把「不操作次数」放在显眼位置：如果一天 10 轮里有 9 轮是不动，
 * 说明市场没机会，这是好事；如果每天都是满仓换来换去，手续费那栏会先出问题。
 */
@Service
public class SimReportService {

    private static final Logger log = LoggerFactory.getLogger(SimReportService.class);

    private final SimAccountRepository accountRepo;
    private final SimPositionRepository positionRepo;
    private final SimOrderRepository orderRepo;
    private final SimDecisionRepository decisionRepo;
    private final SimReportRepository reportRepo;
    private final QuoteClient quoteClient;

    public SimReportService(SimAccountRepository accountRepo,
                            SimPositionRepository positionRepo,
                            SimOrderRepository orderRepo,
                            SimDecisionRepository decisionRepo,
                            SimReportRepository reportRepo,
                            QuoteClient quoteClient) {
        this.accountRepo = accountRepo;
        this.positionRepo = positionRepo;
        this.orderRepo = orderRepo;
        this.decisionRepo = decisionRepo;
        this.reportRepo = reportRepo;
        this.quoteClient = quoteClient;
    }

    /**
     * 生成（或重新生成）某日报告。同一天重复调用会覆盖，保证「昨天的报告」口径稳定。
     */
    @Transactional
    public SimReport generate(Long accountId, LocalDate date) {
        SimAccount account = accountRepo.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("账户不存在"));
        List<SimPosition> positions = positionRepo.findByAccountIdOrderByCodeAsc(accountId);
        List<SimOrder> orders = orderRepo.findByAccountIdAndTradeDateOrderByTradeTimeAsc(accountId, date);
        List<SimDecision> decisions = decisionRepo.findByAccountIdAndTradeDateOrderByDecideTimeAsc(accountId, date);

        double cash = nz(account.getCash());

        // 持仓市值（用当前报价；取不到就退回成本价，并标注）
        double positionValue = 0;
        List<String> priceMissed = new ArrayList<>();
        for (SimPosition p : positions) {
            double px = costFallback(p);
            if (p.getSecid() != null) {
                try {
                    List<QuoteSnapshot> qs = quoteClient.fetchQuotes(List.of(p.getSecid()), true);
                    if (!qs.isEmpty() && qs.get(0).price() != null && qs.get(0).price() > 0) {
                        px = qs.get(0).price();
                    } else {
                        priceMissed.add(p.getCode());
                    }
                } catch (Exception ex) {
                    priceMissed.add(p.getCode());
                }
            }
            positionValue += px * nz(p.getShares());
        }
        double totalAsset = cash + positionValue;

        // 当日成交统计
        int buyCount = 0;
        int sellCount = 0;
        double totalFee = 0;
        double realizedPnl = 0;
        for (SimOrder o : orders) {
            if ("BUY".equals(o.getDirection())) {
                buyCount++;
            } else if ("SELL".equals(o.getDirection())) {
                sellCount++;
                realizedPnl += nz(o.getRealizedPnl());
            }
            totalFee += nz(o.getTotalFee());
        }

        int decisionCount = 0;
        int holdCount = 0;
        int rejectCount = 0;
        for (SimDecision d : decisions) {
            if ("SKIP".equals(d.getAction())) {
                continue;
            }
            decisionCount++;
            if ("HOLD".equals(d.getAction())) {
                holdCount++;
            }
            if (Boolean.FALSE.equals(d.getExecuted()) && d.getRejectReason() != null) {
                rejectCount++;
            }
        }

        // 前一日净值 → 当日盈亏。
        // 基准取「上一个有报告的交易日」：如果中间隔了几天没生成报告，这里算出来的其实是区间盈亏，
        // 所以下面按基准日是否等于上一交易日来区分口径，避免把 3 天的涨跌标成「今日 -x%」。
        Optional<SimReport> prevReport = reportRepo.findByAccountIdOrderByReportDateDesc(accountId, PageRequest.of(0, 5))
                .stream()
                .filter(r -> r.getReportDate() != null && r.getReportDate().isBefore(date))
                .findFirst();
        LocalDate expectedPrev = prevTradingDay(date);
        boolean contiguous = prevReport.map(r -> expectedPrev.equals(r.getReportDate())).orElse(false);
        double prevAsset = prevReport.map(SimReport::getTotalAsset).orElse(nz(account.getInitialCapital()));
        double dayPnl = totalAsset - prevAsset;
        double dayPnlPct = prevAsset > 0 ? dayPnl / prevAsset * 100 : 0;
        double totalReturnPct = nz(account.getInitialCapital()) > 0
                ? (totalAsset / nz(account.getInitialCapital()) - 1) * 100 : 0;

        // 沪深300 当日涨跌
        double benchPct = benchmarkPct();

        SimReport report = reportRepo.findByAccountIdAndReportDate(accountId, date).orElseGet(SimReport::new);
        report.setAccountId(accountId);
        report.setReportDate(date);
        report.setTotalAsset(round2(totalAsset));
        report.setCash(round2(cash));
        report.setPositionValue(round2(positionValue));
        report.setDayPnl(round2(dayPnl));
        report.setDayPnlPct(round2(dayPnlPct));
        report.setTotalReturnPct(round2(totalReturnPct));
        report.setBuyCount(buyCount);
        report.setSellCount(sellCount);
        report.setDecisionCount(decisionCount);
        report.setHoldCount(holdCount);
        report.setRejectCount(rejectCount);
        report.setTotalFee(round2(totalFee));
        report.setRealizedPnl(round2(realizedPnl));
        report.setPositionCount(positions.size());
        report.setBenchmarkPct(round2(benchPct));
        report.setExcessPct(round2(dayPnlPct - benchPct));
        report.setMarketNote(marketNote(benchPct));
        report.setSummary(buildSummary(date, account, totalAsset, cash, positionValue, dayPnl, dayPnlPct,
                totalReturnPct, benchPct, buyCount, sellCount, decisions, positions, orders,
                totalFee, realizedPnl, priceMissed, contiguous, prevAsset));
        report.setOutlook(buildOutlook(positions, account, decisions));
        return reportRepo.save(report);
    }

    /**
     * 从当天的 HOLD 记录里取出「为什么不动」的真实归因。
     *
     * <p>取<b>最后一条</b>而不是第一条：一天 10 轮，最后一轮的口径最接近收盘时的真实状态。
     * 如果当天没有任何带归因的 HOLD（例如全天都在买卖），返回 null 让调用方走兜底文案。
     */
    private String whyNotBought(List<SimDecision> decisions) {
        if (decisions == null || decisions.isEmpty()) {
            return null;
        }
        for (int i = decisions.size() - 1; i >= 0; i--) {
            SimDecision d = decisions.get(i);
            if ("HOLD".equals(d.getAction()) && d.getBasis() != null
                    && d.getBasis().contains("只中：")) {
                // basis 形如「全池 45 只，40 只中：趋势门未过 18、共振不足 12」，
                // 去掉前缀「全池 N 只，」让正文更紧凑
                String basis = d.getBasis();
                String reason = d.getReason();
                StringBuilder sb = new StringBuilder();
                int idx = basis.indexOf("只中：");
                sb.append(idx >= 0 ? basis.substring(idx) : basis);
                if (reason != null && !reason.isBlank()) {
                    // reason 里带「最接近买点：xxx」，拆出来单独成句更好读
                    int near = reason.indexOf("最接近买点：");
                    if (near >= 0) {
                        sb.append("。").append(reason.substring(near));
                    }
                }
                return sb.toString();
            }
        }
        return null;
    }

    private String buildSummary(LocalDate date, SimAccount account, double totalAsset, double cash,
                                double positionValue, double dayPnl, double dayPnlPct, double totalReturnPct,
                                double benchPct, int buyCount, int sellCount, List<SimDecision> decisions,
                                List<SimPosition> positions, List<SimOrder> orders,
                                double totalFee, double realizedPnl, List<String> priceMissed,
                                boolean contiguous, double prevAsset) {
        StringBuilder sb = new StringBuilder();
        sb.append("【").append(date).append(" 模拟盘复盘】\n\n");

        sb.append("## 一、账户\n");
        sb.append(String.format("总资产 %.2f 元（现金 %.2f + 持仓市值 %.2f），仓位 %.1f%%。\n",
                totalAsset, cash, positionValue, totalAsset > 0 ? positionValue / totalAsset * 100 : 0));
        if (contiguous) {
            sb.append(String.format("当日盈亏 %+.2f 元（%+.2f%%），沪深300 %+.2f%%，超额 %+.2f%%。\n",
                    dayPnl, dayPnlPct, benchPct, dayPnlPct - benchPct));
        } else {
            // 中间有缺报告的日子，这个数其实是「距上次报告以来」的区间盈亏，不能标成单日
            sb.append(String.format("距上次报告累计变动 %+.2f 元（%+.2f%%），沪深300 当日 %+.2f%%，当日超额 %+.2f%%。\n",
                    dayPnl, dayPnlPct, benchPct, dayPnlPct - benchPct));
            sb.append("（注：上一个交易日的报告缺失，以上为区间变动，非单日盈亏。）\n");
        }
        sb.append(String.format("累计收益 %+.2f%%（初始本金 %.2f 元）。\n\n",
                totalReturnPct, nz(account.getInitialCapital())));

        sb.append("## 二、今日动作\n");
        int holdOnly = 0;
        for (SimDecision d : decisions) {
            if ("HOLD".equals(d.getAction())) {
                holdOnly++;
            }
        }
        if (buyCount == 0 && sellCount == 0) {
            sb.append(String.format("今天没有成交。共决策 %d 次，其中 %d 次选择不操作。\n",
                    countRealDecisions(decisions), holdOnly));
            // 读当天最后一条 HOLD 的真实归因，而不是写一句每天都一样的套话。
            // 这句话以前是硬编码的「没有票满足≥2共振+趋势门+非分歧日」——它永远成立，所以永远没有信息量。
            String why = whyNotBought(decisions);
            sb.append(why != null
                    ? "为什么不动：" + why + "\n\n"
                    : "不操作也是决策：候选池内没有票同时满足「≥2 零件共振 + 趋势门 + 非分歧日」，按纪律空着。\n\n");
        } else {
            sb.append(String.format("买入 %d 笔，卖出 %d 笔，共决策 %d 次（其中 %d 次不动）。\n",
                    buyCount, sellCount, countRealDecisions(decisions), holdOnly));
            for (SimOrder o : orders) {
                sb.append(String.format("- %s %s %s %s 股 @%.3f，金额 %.2f，费用 %.2f%s\n",
                        "BUY".equals(o.getDirection()) ? "买入" : "卖出",
                        o.getCode(), o.getName(), fmt(o.getShares()), nz(o.getFillPrice()),
                        nz(o.getAmount()), nz(o.getTotalFee()),
                        o.getRealizedPnl() != null ? String.format("，已实现 %+.2f", o.getRealizedPnl()) : ""));
            }
            sb.append('\n');
        }

        sb.append("## 三、成本与纪律\n");
        sb.append(String.format("今日手续费合计 %.2f 元。", totalFee));
        if (totalFee > 0) {
            double feeRatio = totalAsset > 0 ? totalFee / totalAsset * 100 : 0;
            sb.append(String.format("占总资产 %.3f%%。", feeRatio));
            if (feeRatio > 0.3) {
                sb.append("⚠ 换手偏高，成本正在侵蚀收益，明天该少动。");
            }
        }
        sb.append('\n');
        if (sellCount > 0) {
            sb.append(String.format("已实现盈亏 %+.2f 元。\n", realizedPnl));
        }
        // 纪律检查：有没有持仓越过止损线却还拿着
        int broken = 0;
        for (SimPosition p : positions) {
            if (p.getStopPrice() != null && p.getCostPrice() != null) {
                // 这里只看成本，不看实时价（实时价需另取），够用
                if (nz(p.getCostPrice()) < nz(p.getStopPrice())) {
                    broken++;
                }
            }
        }
        if (broken > 0) {
            sb.append(String.format("⚠ 有 %d 只持仓成本已低于止损线，检查是否该执行纪律。\n", broken));
        }
        sb.append('\n');

        sb.append("## 四、当前持仓\n");
        if (positions.isEmpty()) {
            sb.append("空仓。\n\n");
        } else {
            for (SimPosition p : positions) {
                double pnl = 0;
                double cost = nz(p.getCostAmount());
                double shares = nz(p.getShares());
                sb.append(String.format("- %s %s：%.0f 股（可卖 %.0f），成本 %.3f，成本金额 %.2f，止损 %.2f%s\n",
                        p.getCode(), p.getName(), shares, nz(p.getAvailableShares()),
                        nz(p.getCostPrice()), cost, nz(p.getStopPrice()),
                        p.getIndustry() != null ? "，行业 " + p.getIndustry() : ""));
            }
            sb.append(String.format("\n持仓 %d 只，仓位 %.1f%%。\n\n",
                    positions.size(), totalAsset > 0 ? positionValue / totalAsset * 100 : 0));
        }
        if (!priceMissed.isEmpty()) {
            sb.append("注：").append(String.join("、", priceMissed))
              .append(" 未取到实时价，市值按成本价估算，净值可能有偏差。\n\n");
        }

        return sb.toString();
    }

    private String buildOutlook(List<SimPosition> positions, SimAccount account, List<SimDecision> decisions) {
        StringBuilder sb = new StringBuilder();
        if (positions.isEmpty()) {
            sb.append("空仓状态。明天开盘先看候选池里有没有同时满足共振与趋势门的票；");
            sb.append("没有就继续空着，不为了「有仓位」而买入。\n");
        } else {
            sb.append("持仓管理要点：\n");
            for (SimPosition p : positions) {
                if (p.getStopPrice() != null && p.getStopPrice() > 0) {
                    sb.append(String.format("- %s %s：止损 %.2f，破了就走，不留观察仓。\n",
                            p.getCode(), p.getName(), p.getStopPrice()));
                }
            }
            double available = nz(account.getCash());
            if (available > 0) {
                sb.append(String.format("- 可用现金 %.2f 元，够买一手才考虑新开仓。\n", available));
            }
        }
        sb.append("提醒：本报告由模拟盘自动生成，用于检验纪律与打法，不构成投资建议。\n");
        return sb.toString();
    }

    private int countRealDecisions(List<SimDecision> decisions) {
        int n = 0;
        for (SimDecision d : decisions) {
            if (!"SKIP".equals(d.getAction())) {
                n++;
            }
        }
        return n;
    }

    private double benchmarkPct() {
        try {
            List<QuoteSnapshot> idx = quoteClient.fetchIndices();
            for (QuoteSnapshot q : idx) {
                if (q.code() != null && q.code().startsWith("000300") && q.pctChange() != null) {
                    return q.pctChange();
                }
            }
        } catch (Exception ex) {
            log.debug("取沪深300失败：{}", ex.getMessage());
        }
        return 0;
    }

    private String marketNote(double benchPct) {
        if (benchPct >= 2) {
            return String.format("沪深300 大涨 %+.2f%%，普涨日", benchPct);
        }
        if (benchPct >= 0.5) {
            return String.format("沪深300 上涨 %+.2f%%，偏强", benchPct);
        }
        if (benchPct > -0.5) {
            return String.format("沪深300 %+.2f%%，横盘震荡", benchPct);
        }
        if (benchPct > -2) {
            return String.format("沪深300 下跌 %+.2f%%，偏弱", benchPct);
        }
        return String.format("沪深300 大跌 %+.2f%%，弱势", benchPct);
    }

    private static LocalDate prevTradingDay(LocalDate d) {
        LocalDate p = d.minusDays(1);
        for (int i = 0; i < 10; i++) {
            if (com.yan.stockreview.util.TradingCalendar.isTradingDay(p)) {
                return p;
            }
            p = p.minusDays(1);
        }
        return p;
    }

    private static double costFallback(SimPosition p) {
        return nz(p.getCostPrice()) > 0 ? nz(p.getCostPrice()) : 0;
    }

    private static double nz(Double v) {
        return v == null ? 0 : v;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String fmt(Double v) {
        return v == null ? "0" : String.format("%.0f", v);
    }
}
