package com.yan.stockreview.sim;

import com.yan.stockreview.dto.KlineBar;
import com.yan.stockreview.dto.QuoteSnapshot;
import com.yan.stockreview.entity.SimAccount;
import com.yan.stockreview.entity.SimCandidate;
import com.yan.stockreview.entity.SimDecision;
import com.yan.stockreview.entity.SimOrder;
import com.yan.stockreview.entity.SimPosition;
import com.yan.stockreview.market.QuoteClient;
import com.yan.stockreview.repository.SimAccountRepository;
import com.yan.stockreview.repository.SimCandidateRepository;
import com.yan.stockreview.repository.SimDecisionRepository;
import com.yan.stockreview.repository.SimOrderRepository;
import com.yan.stockreview.repository.SimPositionRepository;
import com.yan.stockreview.util.TradingCalendar;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 一轮决策的完整编排：结算 → 选池 → 先看卖出 → 再看买入 → 落库。
 *
 * <p><b>顺序很重要</b>，而且是有意的：
 * <ol>
 *   <li><b>先跑 T+1 日结</b>：昨天的买入今天才可卖，不先结算，今天所有卖出都会撞上「T+1 限制」。</li>
 *   <li><b>先处理卖出</b>：持仓破止损必须先走，避免「还在评估买什么」的时候，已经该割的票继续亏。
 *       先卖还能腾出现金，后面的买入判断才不会因为「钱不够」而失真。</li>
 *   <li><b>再看买入</b>：逐只评估候选池，选信号最强的一只。一轮最多买一只——
 *       30 分钟一轮、一天 8 轮，一次买一只能让建仓节奏自然放缓，也符合「不满仓、分批」的纪律。</li>
 *   <li><b>不操作也落库</b>：HOLD 记录和成交记录一样重要，否则看不出策略的真实节奏。</li>
 * </ol>
 *
 * <p>AI 与规则的配合：规则先给出「哪些票有信号」，AI 在这个有信号的子集里做取舍。
 * AI 不可用、超时、返回非法内容时，直接采用规则结论——功能不断档，只是少了解释性。
 */
@Service
public class SimDecisionService {

    private static final Logger log = LoggerFactory.getLogger(SimDecisionService.class);

    /** 单票最大仓位（占总资产%） */
    @Value("${sim.risk.max-single-pct:25}")
    private double maxSinglePct;

    /** 总仓位上限（%） */
    @Value("${sim.risk.max-total-pct:80}")
    private double maxTotalPct;

    /** 单轮最多评估多少只候选（控制耗时） */
    @Value("${sim.scan.max-evaluate:20}")
    private int maxEvaluate;

    /** 是否启用 AI */
    @Value("${sim.ai.enabled:true}")
    private boolean aiEnabled;

    private final SimAccountRepository accountRepo;
    private final SimPositionRepository positionRepo;
    private final SimOrderRepository orderRepo;
    private final SimDecisionRepository decisionRepo;
    private final SimCandidateRepository candidateRepo;
    private final SimTradingService tradingService;
    private final SimPoolService poolService;
    private final SimAiService aiService;
    private final QuoteClient quoteClient;

    public SimDecisionService(SimAccountRepository accountRepo,
                              SimPositionRepository positionRepo,
                              SimOrderRepository orderRepo,
                              SimDecisionRepository decisionRepo,
                              SimCandidateRepository candidateRepo,
                              SimTradingService tradingService,
                              SimPoolService poolService,
                              SimAiService aiService,
                              QuoteClient quoteClient) {
        this.accountRepo = accountRepo;
        this.positionRepo = positionRepo;
        this.orderRepo = orderRepo;
        this.decisionRepo = decisionRepo;
        this.candidateRepo = candidateRepo;
        this.tradingService = tradingService;
        this.poolService = poolService;
        this.aiService = aiService;
        this.quoteClient = quoteClient;
    }

    /** 一轮决策的汇总结果，给接口和日志用 */
    public record RoundResult(
            boolean ran,
            String skippedReason,
            int scanned,
            int buyCount,
            int sellCount,
            int holdCount,
            List<String> actions,
            long elapsedMs
    ) {}

    /** 盘前预筛候选池，返回池大小。不产生决策记录。 */
    public int prewarmPool(Long accountId) {
        return poolService.ensurePool(accountId, false).size();
    }

    /**
     * 执行一轮决策。
     *
     * @param automatic true=定时触发，false=手动触发
     */
    public RoundResult runRound(Long accountId, boolean automatic) {
        long start = System.currentTimeMillis();
        SimAccount account = accountRepo.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("账户不存在"));

        // 只在交易时段跑（手动触发仍要求是交易日，避免在周末用陈旧价格下单）
        LocalDateTime now = LocalDateTime.now();
        if (!TradingCalendar.isTradingDay(LocalDate.now())) {
            return new RoundResult(false, "今天不是交易日", 0, 0, 0, 0, List.of(), 0);
        }

        // 1) T+1 日结
        try {
            tradingService.settleDaily(accountId);
        } catch (Exception ex) {
            log.warn("日结失败：{}", ex.getMessage());
        }
        account = accountRepo.findById(accountId).orElse(account);

        // 2) 确保有候选池
        List<SimCandidate> pool;
        try {
            pool = poolService.ensurePool(accountId, false);
        } catch (Exception ex) {
            log.warn("选池失败：{}", ex.getMessage());
            pool = List.of();
        }
        if (pool.isEmpty()) {
            SimDecision d = newDecision(accountId, account, automatic, "SKIP");
            d.setReason("候选池为空（选池接口可能被限流，且无历史池可回退），本轮跳过");
            d.setElapsedMs(System.currentTimeMillis() - start);
            decisionRepo.save(d);
            return new RoundResult(false, "候选池为空", 0, 0, 0, 0, List.of(),
                    System.currentTimeMillis() - start);
        }

        List<SimPosition> positions = positionRepo.findByAccountIdOrderByCodeAsc(accountId);
        Map<String, QuoteSnapshot> quotes = loadQuotes(pool, positions);

        List<String> actions = new ArrayList<>();
        int buyCount = 0;
        int sellCount = 0;
        int holdCount = 0;

        // 3) 先处理卖出：止损优先
        SellOutcome sellOutcome = handleSells(accountId, account, positions, quotes, automatic);
        sellCount += sellOutcome.sellCount;
        holdCount += sellOutcome.holdCount;
        actions.addAll(sellOutcome.actions);

        // 重新读账户（卖出后现金变了）
        account = accountRepo.findById(accountId).orElse(account);
        positions = positionRepo.findByAccountIdOrderByCodeAsc(accountId);

        // 4) 再处理买入
        BuyOutcome buyOutcome = handleBuys(accountId, account, positions, pool, quotes, automatic);
        buyCount += buyOutcome.buyCount;
        holdCount += buyOutcome.holdCount;
        actions.addAll(buyOutcome.actions);

        // 5) 如果全程没动作，记一条 HOLD 说明「评估过了但不动」
        if (buyCount == 0 && sellCount == 0) {
            SimDecision d = newDecision(accountId, account, automatic, "HOLD");
            d.setScannedCount(pool.size());
            d.setBasis("全池 " + pool.size() + " 只，无票达到开仓/止损条件");
            d.setReason(String.join("；", actions.isEmpty()
                    ? List.of("候选池内无票满足「≥2 零件共振 + 趋势门 + 非分歧日」，按纪律不操作")
                    : actions.subList(0, Math.min(actions.size(), 3))));
            d.setElapsedMs(System.currentTimeMillis() - start);
            decisionRepo.save(d);
        }

        long elapsed = System.currentTimeMillis() - start;
        log.info("决策轮次完成 account={} 扫描={} 买={} 卖={} 不动={} 耗时={}ms 引擎={}",
                accountId, pool.size(), buyCount, sellCount, holdCount, elapsed,
                aiService.available() && aiEnabled ? "AI+规则" : "规则");
        return new RoundResult(true, null, pool.size(), buyCount, sellCount, holdCount, actions, elapsed);
    }

    // ---------- 卖出 ----------

    private record SellOutcome(int sellCount, int holdCount, List<String> actions) {}

    private SellOutcome handleSells(Long accountId, SimAccount account, List<SimPosition> positions,
                                    Map<String, QuoteSnapshot> quotes, boolean automatic) {
        int sellCount = 0;
        int holdCount = 0;
        List<String> actions = new ArrayList<>();
        if (positions.isEmpty()) {
            return new SellOutcome(0, 0, actions);
        }

        for (SimPosition p : positions) {
            QuoteSnapshot q = quotes.get(p.getCode());
            if (q == null || q.price() == null || q.price() <= 0) {
                continue;
            }
            double price = q.price();
            double cost = p.getCostPrice() == null ? 0 : p.getCostPrice();
            double pnlPct = cost > 0 ? (price / cost - 1) * 100 : 0;
            double stop = p.getStopPrice() == null ? (cost > 0 ? cost * 0.92 : 0) : p.getStopPrice();
            boolean stopBroken = stop > 0 && price <= stop;

            // 卖出判断：止损破线，或规则给出 SELL 信号
            String sellReason = null;
            if (stopBroken) {
                sellReason = String.format("跌破纪律线 %.2f（现价 %.2f，浮亏 %.1f%%），按纪律止损", stop, price, pnlPct);
            } else {
                List<KlineBar> bars = safeKline(p.getSecid());
                if (bars != null) {
                    SimRuleEngine.Verdict v = SimRuleEngine.evaluate(bars);
                    if (v != null && "SELL".equals(v.signal())) {
                        sellReason = v.detail();
                    }
                }
            }

            if (sellReason == null) {
                holdCount++;
                // 持仓不动不单独记决策（避免一天几十条噪声），但记入 actions 供汇总
                continue;
            }

            double available = p.getAvailableShares() == null ? 0 : p.getAvailableShares();
            if (available <= 0) {
                SimDecision d = newDecision(accountId, account, automatic, "HOLD");
                d.setCode(p.getCode());
                d.setName(p.getName());
                d.setPrice(price);
                d.setBasis("触发卖出但 T+1 锁定");
                d.setReason(sellReason + "；但今日买入的仓位明日才可卖，今日无法执行");
                d.setRejectReason("T+1 限制");
                decisionRepo.save(d);
                holdCount++;
                continue;
            }

            SimDecision decision = newDecision(accountId, account, automatic,
                    aiService.available() && aiEnabled ? "AI" : "RULE");
            decision.setCode(p.getCode());
            decision.setName(p.getName());
            decision.setPrice(price);
            decision.setShares(available);
            decision.setBasis("持仓风控");
            decision.setReason(sellReason);
            decision.setEngine("RULE");
            decisionRepo.save(decision);

            SimTradingService.Fill fill = tradingService.sell(accountId, p.getCode(), available,
                    "RULE", decision.getId(), sellReason);
            if (fill.ok()) {
                SimOrder o = fill.order();
                decision.setExecuted(true);
                decision.setOrderId(o.getId());
                decision.setReason(sellReason + String.format("；已卖出 %s 股，净收入 %.2f 元，费用 %.2f 元",
                        fmt(o.getShares()), o.getNetCashFlow(), o.getTotalFee()));
                decisionRepo.save(decision);
                sellCount++;
                actions.add(String.format("卖出 %s %s %.0f股 @%.2f（%s）",
                        p.getCode(), p.getName(), o.getShares(), o.getFillPrice(), sellReason));
            } else {
                decision.setExecuted(false);
                decision.setRejectReason(fill.rejectReason());
                decisionRepo.save(decision);
                holdCount++;
                actions.add(String.format("%s 卖出被拦：%s", p.getCode(), fill.rejectReason()));
            }
        }
        return new SellOutcome(sellCount, holdCount, actions);
    }

    // ---------- 买入 ----------

    private record BuyOutcome(int buyCount, int holdCount, List<String> actions) {}

    private BuyOutcome handleBuys(Long accountId, SimAccount account, List<SimPosition> positions,
                                  List<SimCandidate> pool, Map<String, QuoteSnapshot> quotes,
                                  boolean automatic) {
        List<String> actions = new ArrayList<>();
        double cash = account.getCash() == null ? 0 : account.getCash();

        // 总仓位上限检查
        double positionValue = positions.stream()
                .mapToDouble(p -> {
                    QuoteSnapshot q = quotes.get(p.getCode());
                    double px = q != null && q.price() != null ? q.price() : (p.getCostPrice() == null ? 0 : p.getCostPrice());
                    return px * (p.getShares() == null ? 0 : p.getShares());
                }).sum();
        double totalAsset = cash + positionValue;
        double currentPct = totalAsset > 0 ? positionValue / totalAsset * 100 : 0;
        if (currentPct >= maxTotalPct) {
            return new BuyOutcome(0, 1, List.of(String.format("总仓位已达 %.1f%%，超过上限 %.0f%%，暂停买入",
                    currentPct, maxTotalPct)));
        }

        // 已在持仓里的票，这一轮不再加仓（避免重复建仓、也避免同一只票反复加）
        java.util.Set<String> heldCodes = positions.stream()
                .map(SimPosition::getCode).collect(java.util.stream.Collectors.toSet());

        // 评估候选池，收集有 BUY 信号的票
        record Scored(SimCandidate cand, SimRuleEngine.Verdict verdict, double strength) {}
        List<Scored> buySignals = new ArrayList<>();
        int evaluated = 0;
        for (SimCandidate c : pool) {
            if (c.getCode() == null || heldCodes.contains(c.getCode())) {
                continue;
            }
            if (evaluated >= maxEvaluate) {
                break;
            }
            evaluated++;
            List<KlineBar> bars = safeKline(c.getSecid());
            if (bars == null) {
                continue;
            }
            SimRuleEngine.Verdict v = SimRuleEngine.evaluate(bars);
            if (v == null) {
                continue;
            }
            // 标记已评估
            c.setEvaluated(true);
            if ("BUY".equals(v.signal())) {
                // 强度 = 共振票数 × 10 + 选池评分 / 10（共振优先，评分做次要排序）
                double strength = v.buyVotes() * 10 + (c.getScore() == null ? 0 : c.getScore()) / 10.0;
                buySignals.add(new Scored(c, v, strength));
            }
        }
        candidateRepo.saveAll(pool);

        if (buySignals.isEmpty()) {
            actions.add(String.format("评估 %d 只候选，无一只满足建仓条件", evaluated));
            return new BuyOutcome(0, 1, actions);
        }

        buySignals.sort(Comparator.comparingDouble((Scored s) -> s.strength).reversed());

        // AI 在有信号的子集里做取舍
        Scored chosen = buySignals.get(0);
        String engine = "RULE";
        String aiReason = null;
        String aiRaw = null;
        boolean aiUsed = false;
        Double aiPct = null;

        if (aiEnabled && aiService.available()) {
            try {
                List<Map<String, Object>> candViews = new ArrayList<>();
                for (Scored s : buySignals.subList(0, Math.min(buySignals.size(), 8))) {
                    QuoteSnapshot q = quotes.get(s.cand.getCode());
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("code", s.cand.getCode());
                    m.put("name", s.cand.getName());
                    m.put("industry", s.cand.getIndustry());
                    m.put("price", q != null ? q.price() : null);
                    m.put("score", s.cand.getScore());
                    m.put("signal", s.verdict.detail());
                    candViews.add(m);
                }
                List<Map<String, Object>> posViews = new ArrayList<>();
                for (SimPosition p : positions) {
                    QuoteSnapshot q = quotes.get(p.getCode());
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("code", p.getCode());
                    m.put("name", p.getName());
                    m.put("shares", p.getShares());
                    m.put("costPrice", p.getCostPrice());
                    m.put("price", q != null ? q.price() : null);
                    double pnlPct = p.getCostPrice() != null && p.getCostPrice() > 0 && q != null && q.price() != null
                            ? (q.price() / p.getCostPrice() - 1) * 100 : 0;
                    m.put("pnlPct", String.format("%.1f", pnlPct));
                    double stop = p.getStopPrice() == null ? 0 : p.getStopPrice();
                    m.put("toStop", stop > 0 && q != null && q.price() != null
                            ? String.format("%.1f%%", (q.price() / stop - 1) * 100) : "-");
                    posViews.add(m);
                }
                String ctx = String.format("交易日 %s，当前时间 %s，候选池 %d 只，有买入信号 %d 只。",
                        LocalDate.now(), LocalDateTime.now().toLocalTime().withNano(0),
                        pool.size(), buySignals.size());
                SimAiService.Advice advice = aiService.decide(cash, totalAsset, candViews, posViews, ctx);
                aiRaw = advice.raw();
                if (advice.fromAi() && "BUY".equals(advice.action()) && advice.code() != null) {
                    // AI 选择了某只票：以 AI 的选择为准（但必须仍在有信号的子集内）
                    for (Scored s : buySignals) {
                        if (s.cand.getCode().equals(advice.code())) {
                            chosen = s;
                            aiUsed = true;
                            engine = "AI";
                            aiReason = advice.reason();
                            aiPct = advice.positionPct();
                            break;
                        }
                    }
                } else if (advice.fromAi() && "HOLD".equals(advice.action())) {
                    // AI 明确说不买，即使规则有信号也尊重 AI（这是 AI 的核心价值：识别规则看不到的风险）
                    SimDecision d = newDecision(accountId, account, automatic, "HOLD");
                    d.setEngine("AI");
                    d.setScannedCount(evaluated);
                    d.setBasis(String.format("规则发现 %d 只有买入信号，AI 判定不动", buySignals.size()));
                    d.setReason(advice.reason());
                    d.setAiRaw(aiRaw);
                    decisionRepo.save(d);
                    actions.add("AI 覆盖规则信号，本轮不操作：" + advice.reason());
                    return new BuyOutcome(0, 1, actions);
                }
            } catch (Exception ex) {
                log.warn("AI 决策异常，回退规则：{}", ex.getMessage());
            }
        }

        // 计算买入金额：位置百分比 → 股数
        QuoteSnapshot q = quotes.get(chosen.cand.getCode());
        if (q == null || q.price() == null || q.price() <= 0) {
            return new BuyOutcome(0, 1, List.of("选中标取不到现价，本轮不操作"));
        }
        double price = q.price();
        // 仓位：AI 给了百分比就用它，否则默认 15%
        double targetPct = aiPct != null ? aiPct : 15.0;
        double budget = totalAsset * targetPct / 100.0;
        // 硬约束：单票不超过总资产 25%，且不超过可用现金
        budget = Math.min(budget, totalAsset * maxSinglePct / 100.0);
        budget = Math.min(budget, cash * 0.98);
        double shares = Math.floor(budget / price / AShareRules.LOT_SIZE) * AShareRules.LOT_SIZE;
        if (shares < AShareRules.LOT_SIZE) {
            return new BuyOutcome(0, 1, List.of(String.format(
                    "资金不足以买入一手（需 %.0f 元，可用 %.2f 元）", price * AShareRules.LOT_SIZE, cash)));
        }

        SimDecision decision = newDecision(accountId, account, automatic, engine);
        decision.setCode(chosen.cand.getCode());
        decision.setName(chosen.cand.getName());
        decision.setPrice(price);
        decision.setShares(shares);
        decision.setBasis(chosen.verdict.detail() + "｜选池评分 " + chosen.cand.getScore());
        decision.setReason(aiUsed && aiReason != null ? aiReason : chosen.verdict.detail());
        decision.setAiRaw(aiRaw);
        decision.setEngine(engine);
        decisionRepo.save(decision);

        SimTradingService.Fill fill = tradingService.buy(accountId, chosen.cand.getCode(),
                chosen.cand.getName(), chosen.cand.getSecid(), shares, engine, decision.getId(),
                chosen.verdict.detail(), chosen.cand.getIndustry());
        if (fill.ok()) {
            SimOrder o = fill.order();
            decision.setExecuted(true);
            decision.setOrderId(o.getId());
            decision.setReason((decision.getReason() == null ? "" : decision.getReason())
                    + String.format("；买入 %s 股 @%.3f，金额 %.2f 元，费用 %.2f 元",
                    fmt(o.getShares()), o.getFillPrice(), o.getAmount(), o.getTotalFee()));
            decisionRepo.save(decision);
            actions.add(String.format("买入 %s %s %.0f股 @%.3f（%s）",
                    chosen.cand.getCode(), chosen.cand.getName(), o.getShares(), o.getFillPrice(),
                    chosen.verdict.detail()));
            return new BuyOutcome(1, 0, actions);
        }
        decision.setExecuted(false);
        decision.setRejectReason(fill.rejectReason());
        decisionRepo.save(decision);
        actions.add(String.format("%s 买入被拦：%s", chosen.cand.getCode(), fill.rejectReason()));
        return new BuyOutcome(0, 1, actions);
    }

    // ---------- 工具 ----------

    private SimDecision newDecision(Long accountId, SimAccount account, boolean automatic, String action) {
        SimDecision d = new SimDecision();
        d.setAccountId(accountId);
        d.setTradeDate(LocalDate.now());
        d.setDecideTime(LocalDateTime.now());
        d.setTrigger(automatic ? "SCHEDULED" : "MANUAL");
        d.setAction(action);
        d.setCashBefore(account.getCash());
        d.setExecuted(false);
        return d;
    }

    /** 批量取报价；失败的跳过，不影响其他票 */
    private Map<String, QuoteSnapshot> loadQuotes(List<SimCandidate> pool, List<SimPosition> positions) {
        List<String> secids = new ArrayList<>();
        for (SimCandidate c : pool) {
            if (c.getSecid() != null) {
                secids.add(c.getSecid());
            }
        }
        for (SimPosition p : positions) {
            if (p.getSecid() != null && !secids.contains(p.getSecid())) {
                secids.add(p.getSecid());
            }
        }
        Map<String, QuoteSnapshot> map = new LinkedHashMap<>();
        if (secids.isEmpty()) {
            return map;
        }
        // 分批取，单批最多 50 只，避免超长 URL
        for (int i = 0; i < secids.size(); i += 50) {
            List<String> batch = secids.subList(i, Math.min(i + 50, secids.size()));
            try {
                for (QuoteSnapshot q : quoteClient.fetchQuotes(batch, true)) {
                    if (q != null && q.code() != null) {
                        map.put(q.code(), q);
                    }
                }
            } catch (Exception ex) {
                log.warn("批量取报价失败（{}-{}）：{}", i, i + batch.size(), ex.getMessage());
            }
        }
        return map;
    }

    /** 安全取 K 线：失败返回 null，绝不让一只票的异常中断整轮决策 */
    private List<KlineBar> safeKline(String secid) {
        if (secid == null || secid.isBlank()) {
            return null;
        }
        try {
            List<KlineBar> bars = quoteClient.fetchKline(secid, 180);
            return bars != null && bars.size() >= 60 ? bars : null;
        } catch (Exception ex) {
            log.debug("取K线失败 {}：{}", secid, ex.getMessage());
            return null;
        }
    }

    private static String fmt(Double v) {
        return v == null ? "0" : String.format("%.0f", v);
    }
}
