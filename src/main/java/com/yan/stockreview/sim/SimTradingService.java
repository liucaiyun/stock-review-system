package com.yan.stockreview.sim;

import com.yan.stockreview.dto.QuoteSnapshot;
import com.yan.stockreview.entity.SimAccount;
import com.yan.stockreview.entity.SimOrder;
import com.yan.stockreview.entity.SimPosition;
import com.yan.stockreview.market.QuoteClient;
import com.yan.stockreview.repository.SimAccountRepository;
import com.yan.stockreview.repository.SimOrderRepository;
import com.yan.stockreview.repository.SimPositionRepository;
import com.yan.stockreview.util.TradingCalendar;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 模拟盘撮合：把「想买/想卖」变成一笔真实口径的成交。
 *
 * <p>这一层负责所有<b>做不到的事</b>，而不是只负责算钱：
 * 资金够不够、T+1 能不能卖、涨停买不进、跌停卖不出、必须整手、ST 的 5% 限制。
 * 拦截时返回明确原因——「为什么没成交」和「成交了什么」一样重要，
 * 否则用户会以为策略没信号，其实是规则挡住了。
 */
@Service
public class SimTradingService {

    private static final Logger log = LoggerFactory.getLogger(SimTradingService.class);

    private final SimAccountRepository accountRepo;
    private final SimPositionRepository positionRepo;
    private final SimOrderRepository orderRepo;
    private final QuoteClient quoteClient;

    public SimTradingService(SimAccountRepository accountRepo,
                             SimPositionRepository positionRepo,
                             SimOrderRepository orderRepo,
                             QuoteClient quoteClient) {
        this.accountRepo = accountRepo;
        this.positionRepo = positionRepo;
        this.orderRepo = orderRepo;
        this.quoteClient = quoteClient;
    }

    /** 撮合结果：成功带订单，失败带原因。 */
    public record Fill(boolean ok, SimOrder order, String rejectReason) {
        static Fill reject(String reason) {
            return new Fill(false, null, reason);
        }
    }

    /**
     * T+1 日结：把每个持仓的可卖数量同步为总持仓。
     *
     * <p>在每天第一次决策前调用。判断依据是 {@code account.settledOn}，
     * 同一天重复调用只做一次，不会把当天刚买的票错误地「解锁」。
     */
    @Transactional
    public void settleDaily(Long accountId) {
        SimAccount account = accountRepo.findById(accountId).orElse(null);
        if (account == null) {
            return;
        }
        LocalDate today = TradingCalendar.lastTradingDay(LocalDate.now());
        if (today.equals(account.getSettledOn())) {
            return;
        }
        List<SimPosition> positions = positionRepo.findByAccountIdOrderByCodeAsc(accountId);
        for (SimPosition p : positions) {
            p.setAvailableShares(p.getShares());
        }
        if (!positions.isEmpty()) {
            positionRepo.saveAll(positions);
        }
        account.setSettledOn(today);
        accountRepo.save(account);
        log.debug("模拟盘日结完成 account={} date={} positions={}", accountId, today, positions.size());
    }

    /** 取当前报价（用于决策与撮合）。 */
    public QuoteSnapshot quote(String secid) {
        List<QuoteSnapshot> list = quoteClient.fetchQuotes(List.of(secid), true);
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * 买入。
     *
     * @param shares 期望股数，会向下取整到整手
     */
    @Transactional
    public Fill buy(Long accountId, String code, String name, String secid, double shares,
                    String source, Long decisionId, String note) {
        return buy(accountId, code, name, secid, shares, source, decisionId, note, null);
    }

    /**
     * 买入（带行业信息）。
     *
     * @param industry 所属行业，用于持仓集中度判断；可为 null
     */
    @Transactional
    public Fill buy(Long accountId, String code, String name, String secid, double shares,
                    String source, Long decisionId, String note, String industry) {
        SimAccount account = accountRepo.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("账户不存在"));
        if (shares <= 0) {
            return Fill.reject("股数为 0");
        }
        double lotShares = AShareRules.roundToLot(shares, code);
        if (lotShares < AShareRules.LOT_SIZE) {
            return Fill.reject("不足一手（" + AShareRules.LOT_SIZE + " 股），无法买入");
        }
        QuoteSnapshot q = quote(secid);
        if (q == null || q.price() == null || !(q.price() > 0)) {
            return Fill.reject("取不到行情，无法撮合");
        }
        double price = q.price();
        if (isLimitUp(q, code, name)) {
            return Fill.reject("已封涨停（" + price + "），买不进去");
        }
        SimTradeCost.Breakdown cost = SimTradeCost.compute(price, lotShares, false);
        double cash = account.getCash() == null ? 0 : account.getCash();
        if (cost.netCashFlow() + cash < 0) {
            // 资金不足：自动缩到能买的最大整手，而不是直接放弃
            double affordable = AShareRules.roundToLot(
                    AShareRules.maxLots(cash, price), code);
            if (affordable < AShareRules.LOT_SIZE) {
                double oneLot = price * AShareRules.LOT_SIZE;
                return Fill.reject(String.format(
                        "资金不足：买入一手（%d 股）约需 %.2f 元，可用仅 %.2f 元",
                        AShareRules.LOT_SIZE, oneLot, cash));
            }
            lotShares = affordable;
            cost = SimTradeCost.compute(price, lotShares, false);
            if (cost.netCashFlow() + cash < 0) {
                return Fill.reject(String.format("资金不足：需 %.2f 元，可用 %.2f 元", -cost.netCashFlow(), cash));
            }
        }

        // 扣现金（netCashFlow 为负）
        account.setCash(round2(cash + cost.netCashFlow()));
        accountRepo.save(account);

        // 持仓加权成本合并
        SimPosition pos = positionRepo.findByAccountIdAndCode(accountId, code).orElse(null);
        if (pos == null) {
            pos = new SimPosition();
            pos.setAccountId(accountId);
            pos.setCode(code);
            pos.setName(name);
            pos.setMarket(marketOf(secid));
            pos.setSecid(secid);
            pos.setShares(0.0);
            pos.setAvailableShares(0.0);
            pos.setCostAmount(0.0);
            pos.setOpenDate(LocalDate.now());
        }
        if (industry != null && !industry.isBlank() && pos.getIndustry() == null) {
            pos.setIndustry(industry);
        }
        double newShares = nz(pos.getShares()) + lotShares;
        double newCost = nz(pos.getCostAmount()) + round2(-cost.netCashFlow());
        pos.setShares(newShares);
        pos.setCostAmount(round2(newCost));
        pos.setCostPrice(newShares > 0 ? round4(newCost / newShares) : 0.0);
        pos.setLastBuyDate(LocalDate.now());
        if (pos.getStopPrice() == null) {
            pos.setStopPrice(round2(price * 0.92));
        }
        pos.setHighestPrice(Math.max(nz(pos.getHighestPrice()), price));
        positionRepo.save(pos);

        SimOrder order = new SimOrder();
        order.setAccountId(accountId);
        order.setCode(code);
        order.setName(name);
        order.setDirection("BUY");
        order.setOrderPrice(price);
        order.setFillPrice(cost.fillPrice());
        order.setShares(lotShares);
        order.setAmount(cost.amount());
        order.setCommission(cost.commission());
        order.setStampTax(cost.stampTax());
        order.setTransferFee(cost.transferFee());
        order.setSlippageCost(cost.slippageCost());
        order.setTotalFee(cost.totalFee());
        order.setNetCashFlow(cost.netCashFlow());
        order.setRealizedPnl(null);
        order.setSource(source);
        order.setDecisionId(decisionId);
        order.setNote(note);
        orderRepo.save(order);
        return new Fill(true, order, null);
    }

    /**
     * 卖出。只能卖可卖部分（T+1 之后才解锁）。
     */
    @Transactional
    public Fill sell(Long accountId, String code, double shares, String source, Long decisionId, String note) {
        SimAccount account = accountRepo.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("账户不存在"));
        SimPosition pos = positionRepo.findByAccountIdAndCode(accountId, code).orElse(null);
        if (pos == null || nz(pos.getShares()) <= 0) {
            return Fill.reject("没有该股票持仓");
        }
        double available = nz(pos.getAvailableShares());
        if (available <= 0) {
            return Fill.reject("T+1 限制：今日买入的股票，明日才能卖出");
        }
        double sellShares = Math.min(Math.floor(shares), available);
        sellShares = AShareRules.roundToLot(sellShares, code);
        // 不足一手的零股允许一次性卖出（A 股规则允许零股必须一次卖完）
        if (sellShares < AShareRules.LOT_SIZE) {
            if (Math.floor(shares) >= available) {
                sellShares = available;
            } else {
                return Fill.reject("可卖数量不足一手（" + available + " 股）");
            }
        }
        if (sellShares <= 0) {
            return Fill.reject("可卖数量为 0");
        }
        if (pos.getSecid() == null) {
            return Fill.reject("持仓缺少行情标识，无法撮合");
        }
        QuoteSnapshot q = quote(pos.getSecid());
        if (q == null || q.price() == null || !(q.price() > 0)) {
            return Fill.reject("取不到行情，无法撮合");
        }
        double price = q.price();
        if (isLimitDown(q, code, pos.getName())) {
            return Fill.reject("已封跌停（" + price + "），卖不出去");
        }
        SimTradeCost.Breakdown cost = SimTradeCost.compute(price, sellShares, true);

        // 已实现盈亏 = 卖出净收入 - 卖出部分对应的成本
        double totalShares = nz(pos.getShares());
        double costPerShare = totalShares > 0 ? nz(pos.getCostAmount()) / totalShares : 0;
        double soldCost = round2(costPerShare * sellShares);
        double realized = round2(-cost.netCashFlow() - soldCost);

        account.setCash(round2(nz(account.getCash()) + cost.netCashFlow()));
        accountRepo.save(account);

        double remain = round4(totalShares - sellShares);
        pos.setShares(remain);
        pos.setAvailableShares(round4(Math.max(0, available - sellShares)));
        pos.setCostAmount(round2(Math.max(0, nz(pos.getCostAmount()) - soldCost)));
        pos.setCostPrice(remain > 0 ? round4(nz(pos.getCostAmount()) / remain) : 0.0);
        if (remain <= 0.0001) {
            positionRepo.delete(pos);
        } else {
            positionRepo.save(pos);
        }

        SimOrder order = new SimOrder();
        order.setAccountId(accountId);
        order.setCode(code);
        order.setName(pos.getName());
        order.setDirection("SELL");
        order.setOrderPrice(price);
        order.setFillPrice(cost.fillPrice());
        order.setShares(sellShares);
        order.setAmount(cost.amount());
        order.setCommission(cost.commission());
        order.setStampTax(cost.stampTax());
        order.setTransferFee(cost.transferFee());
        order.setSlippageCost(cost.slippageCost());
        order.setTotalFee(cost.totalFee());
        order.setNetCashFlow(cost.netCashFlow());
        order.setRealizedPnl(realized);
        order.setSource(source);
        order.setDecisionId(decisionId);
        order.setNote(note);
        orderRepo.save(order);
        return new Fill(true, order, null);
    }

    // ---------- 涨跌停判定 ----------

    private boolean isLimitUp(QuoteSnapshot q, String code, String name) {
        double prevClose = prevCloseOf(q);
        if (!(prevClose > 0) || q.price() == null) {
            return false;
        }
        double limit = AShareRules.limitUpPrice(prevClose, code, AShareRules.isSt(name));
        // 相差不足 1 分视为封板
        return q.price() >= limit - 0.005;
    }

    private boolean isLimitDown(QuoteSnapshot q, String code, String name) {
        double prevClose = prevCloseOf(q);
        if (!(prevClose > 0) || q.price() == null) {
            return false;
        }
        double limit = AShareRules.limitDownPrice(prevClose, code, AShareRules.isSt(name));
        return q.price() <= limit + 0.005;
    }

    /** 用现价与涨跌幅反推昨收，避免额外一次请求 */
    private double prevCloseOf(QuoteSnapshot q) {
        if (q == null || q.price() == null || q.pctChange() == null) {
            return 0;
        }
        double pct = q.pctChange() / 100.0;
        if (Math.abs(1 + pct) < 1e-9) {
            return 0;
        }
        return q.price() / (1 + pct);
    }

    private static String marketOf(String secid) {
        if (secid == null || !secid.contains(".")) {
            return null;
        }
        return "1".equals(secid.split("\\.")[0]) ? "SH" : "SZ";
    }

    private static double nz(Double v) {
        return v == null ? 0 : v;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
