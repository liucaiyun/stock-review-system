package com.yan.stockreview.sim;

import com.yan.stockreview.dto.QuoteSnapshot;
import com.yan.stockreview.entity.SimAccount;
import com.yan.stockreview.entity.SimOrder;
import com.yan.stockreview.entity.SimPosition;
import com.yan.stockreview.repository.SimAccountRepository;
import com.yan.stockreview.repository.SimOrderRepository;
import com.yan.stockreview.repository.SimPositionRepository;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 积存金撮合：把「买 N 克 / 卖 N 克」变成一笔真实口径的成交。
 *
 * <p>这一层负责积存金特有的限制，而不是只算钱：
 * <ul>
 *   <li><b>整克</b>：银行积存金按克交易，1 克起，不足 1 克直接拒绝；</li>
 *   <li><b>T+0</b>：积存金当天买入当天就能赎回（和股票 T+1 不同），所以可卖克数 = 持仓克数；</li>
 *   <li><b>点差</b>：买入价高于参考价、赎回价低于参考价，点差就是全部成本，没有佣金和印花税；</li>
 *   <li><b>交易时段</b>：周一至周五 9:10–22:30，非交易时段拒绝下单，不用陈旧价格成交。</li>
 * </ul>
 * 拦截时返回明确原因——「为什么没成交」和「成交了什么」一样重要。
 */
@Service
public class SimGoldTradingService {

    private static final Logger log = LoggerFactory.getLogger(SimGoldTradingService.class);

    private final SimGoldService goldService;
    private final SimAccountRepository accountRepo;
    private final SimPositionRepository positionRepo;
    private final SimOrderRepository orderRepo;
    private final ApplicationEventPublisher events;

    public SimGoldTradingService(SimGoldService goldService,
                                 SimAccountRepository accountRepo,
                                 SimPositionRepository positionRepo,
                                 SimOrderRepository orderRepo,
                                 ApplicationEventPublisher events) {
        this.goldService = goldService;
        this.accountRepo = accountRepo;
        this.positionRepo = positionRepo;
        this.orderRepo = orderRepo;
        this.events = events;
    }

    /** 撮合结果：成功带订单，失败带原因。 */
    public record Fill(boolean ok, SimOrder order, String rejectReason) {
        static Fill reject(String reason) {
            return new Fill(false, null, reason);
        }
    }

    /**
     * 买入积存金。
     *
     * @param grams 期望克数，会向下取整到整克
     */
    @Transactional
    public Fill buy(Long accountId, double grams, String source, String note) {
        if (!goldService.enabled()) {
            return Fill.reject("积存金模拟盘未启用（sim.gold.enabled=false）");
        }
        SimAccount account = accountRepo.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("积存金账户不存在"));
        int wholeGrams = (int) Math.floor(grams);
        if (wholeGrams < (int) Math.ceil(goldService.minGram())) {
            return Fill.reject("最小交易单位 " + fmtGram(goldService.minGram()) + " 克，请按整克下单");
        }
        String timeReject = checkSession();
        if (timeReject != null) {
            return Fill.reject(timeReject);
        }
        QuoteSnapshot q = goldService.quote();
        if (q == null || q.price() == null || !(q.price() > 0)) {
            return Fill.reject("取不到上海金行情，无法撮合");
        }
        double quote = q.price();
        SimGoldCost.Breakdown cost = SimGoldCost.compute(quote, wholeGrams, false, goldService.spreadPct());
        double cash = nz(account.getCash());
        if (cost.netCashFlow() + cash < 0) {
            // 资金不足：缩到能买的最大整克数，而不是直接放弃
            int affordable = AShareRules.maxGoldGrams(cash, cost.fillPrice());
            if (affordable < (int) Math.ceil(goldService.minGram())) {
                return Fill.reject(String.format(
                        "资金不足：买 %s 克约需 %.2f 元，可用仅 %.2f 元",
                        fmtGram(wholeGrams), -cost.netCashFlow(), cash));
            }
            wholeGrams = affordable;
            cost = SimGoldCost.compute(quote, wholeGrams, false, goldService.spreadPct());
            if (cost.netCashFlow() + cash < 0) {
                return Fill.reject(String.format("资金不足：需 %.2f 元，可用 %.2f 元", -cost.netCashFlow(), cash));
            }
        }

        double cashAfter = round2(cash + cost.netCashFlow());
        account.setCash(cashAfter);
        accountRepo.save(account);

        SimPosition pos = positionRepo.findByAccountIdAndCode(accountId, AShareRules.GOLD_CODE).orElse(null);
        if (pos == null) {
            pos = new SimPosition();
            pos.setAccountId(accountId);
            pos.setCode(AShareRules.GOLD_CODE);
            pos.setName(SimGoldService.GOLD_NAME);
            pos.setMarket("SGE");
            pos.setSecid(AShareRules.GOLD_SECID);
            pos.setShares(0.0);
            pos.setAvailableShares(0.0);
            pos.setCostAmount(0.0);
            pos.setOpenDate(LocalDate.now());
        }
        double newGrams = nz(pos.getShares()) + wholeGrams;
        double newCost = nz(pos.getCostAmount()) + round2(-cost.netCashFlow());
        pos.setShares(newGrams);
        // 积存金 T+0：当日买入当日可赎回
        pos.setAvailableShares(newGrams);
        pos.setCostAmount(round2(newCost));
        pos.setCostPrice(newGrams > 0 ? round4(newCost / newGrams) : 0.0);
        pos.setLastBuyDate(LocalDate.now());
        // 积存金不套用股票的 -8% 纪律线，避免页面显示一个并不存在的止损价
        pos.setStopPrice(null);
        pos.setHighestPrice(Math.max(nz(pos.getHighestPrice()), quote));
        positionRepo.save(pos);

        SimOrder order = new SimOrder();
        fillOrderFields(order, accountId, "BUY", quote, cost, wholeGrams, source, note);
        order.setRealizedPnl(null);
        applySnapshot(order, cashAfter, newGrams, quote);
        orderRepo.save(order);
        publishFilled(accountId);
        log.info("积存金买入 account={} {} 克 @{} 点差成本 {}", accountId, wholeGrams,
                cost.fillPrice(), cost.spreadCost());
        return new Fill(true, order, null);
    }

    /**
     * 赎回（卖出）积存金。T+0：买入当日即可赎回。
     */
    @Transactional
    public Fill sell(Long accountId, double grams, String source, String note) {
        if (!goldService.enabled()) {
            return Fill.reject("积存金模拟盘未启用（sim.gold.enabled=false）");
        }
        SimAccount account = accountRepo.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("积存金账户不存在"));
        SimPosition pos = positionRepo.findByAccountIdAndCode(accountId, AShareRules.GOLD_CODE).orElse(null);
        if (pos == null || nz(pos.getShares()) <= 0) {
            return Fill.reject("没有积存金持仓");
        }
        int requested = (int) Math.floor(grams);
        int available = (int) Math.floor(nz(pos.getAvailableShares()));
        int sellGrams = Math.min(requested, available);
        if (sellGrams < (int) Math.ceil(goldService.minGram())) {
            return Fill.reject("可卖克数不足 " + fmtGram(goldService.minGram()) + " 克");
        }
        String timeReject = checkSession();
        if (timeReject != null) {
            return Fill.reject(timeReject);
        }
        QuoteSnapshot q = goldService.quote();
        if (q == null || q.price() == null || !(q.price() > 0)) {
            return Fill.reject("取不到上海金行情，无法撮合");
        }
        double quote = q.price();
        SimGoldCost.Breakdown cost = SimGoldCost.compute(quote, sellGrams, true, goldService.spreadPct());

        double totalGrams = nz(pos.getShares());
        double costPerGram = totalGrams > 0 ? nz(pos.getCostAmount()) / totalGrams : 0;
        double soldCost = round2(costPerGram * sellGrams);
        double realized = round2(cost.netCashFlow() - soldCost);

        double cashAfter = round2(nz(account.getCash()) + cost.netCashFlow());
        account.setCash(cashAfter);
        accountRepo.save(account);

        double remain = round4(totalGrams - sellGrams);
        if (remain <= 0.0001) {
            positionRepo.delete(pos);
        } else {
            pos.setShares(remain);
            pos.setAvailableShares(round4(Math.max(0, nz(pos.getAvailableShares()) - sellGrams)));
            pos.setCostAmount(round2(Math.max(0, nz(pos.getCostAmount()) - soldCost)));
            pos.setCostPrice(remain > 0 ? round4(nz(pos.getCostAmount()) / remain) : 0.0);
            positionRepo.save(pos);
        }

        SimOrder order = new SimOrder();
        fillOrderFields(order, accountId, "SELL", quote, cost, sellGrams, source, note);
        order.setRealizedPnl(realized);
        applySnapshot(order, cashAfter, Math.max(0, remain), quote);
        orderRepo.save(order);
        publishFilled(accountId);
        log.info("积存金卖出 account={} {} 克 @{} 点差成本 {} 已实现 {}",
                accountId, sellGrams, cost.fillPrice(), cost.spreadCost(), realized);
        return new Fill(true, order, null);
    }

    /** 通知邮件任务：有新成交，立刻检查一次（不等 10 分钟轮询） */
    private void publishFilled(Long accountId) {
        try {
            events.publishEvent(new SimOrderFilledEvent(accountId));
        } catch (Exception ex) {
            log.debug("积存金成交通知事件发布失败（不影响成交）：{}", ex.getMessage());
        }
    }

    private String checkSession() {
        if (!goldService.sessionCheck()) {
            return null;
        }
        LocalDateTime now = LocalDateTime.now();
        if (!goldService.inSession(now)) {
            return "非积存金交易时段（" + goldService.sessionText() + "），当前不可下单";
        }
        return null;
    }

    /**
     * 成交后的仓位快照。
     *
     * <p>积存金只有一个标的，所以「该品种占比」就等于「总仓位」；记下来是为了
     * 复盘时能回答「我加这一克时，黄金已经占了我多少钱」，而不是事后按现价倒推。
     */
    private void applySnapshot(SimOrder order, double cashAfter, double gramsAfter, double price) {
        double positionValue = round2(Math.max(0, gramsAfter) * price);
        double totalAsset = round2(cashAfter + positionValue);
        double pct = totalAsset > 0 ? round2(positionValue / totalAsset * 100) : 0;
        order.setCashAfter(round2(cashAfter));
        order.setTotalAssetAfter(totalAsset);
        order.setCodeValueAfter(positionValue);
        order.setCodePctAfter(pct);
        order.setPositionPctAfter(pct);
    }

    private void fillOrderFields(SimOrder order, Long accountId, String direction, double quotePrice,
                                 SimGoldCost.Breakdown cost, double grams, String source, String note) {
        order.setAccountId(accountId);
        order.setCode(AShareRules.GOLD_CODE);
        order.setName(SimGoldService.GOLD_NAME);
        order.setDirection(direction);
        order.setOrderPrice(round2(quotePrice));
        order.setFillPrice(cost.fillPrice());
        order.setShares(grams);
        order.setAmount(cost.amount());
        // 积存金没有佣金/印花税/过户费，成本只有点差
        order.setCommission(0.0);
        order.setStampTax(0.0);
        order.setTransferFee(0.0);
        order.setSlippageCost(cost.spreadCost());
        // totalFee 在积存金口径里就是点差成本，已含在成交价中，不再二次扣现金
        order.setTotalFee(cost.spreadCost());
        order.setNetCashFlow(cost.netCashFlow());
        order.setSource(source);
        order.setNote(note);
    }

    private static String fmtGram(double v) {
        return v == Math.floor(v) ? String.format("%.0f", v) : String.valueOf(v);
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
