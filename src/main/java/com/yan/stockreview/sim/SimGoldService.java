package com.yan.stockreview.sim;

import com.yan.stockreview.dto.QuoteSnapshot;
import com.yan.stockreview.entity.SimAccount;
import com.yan.stockreview.entity.SimOrder;
import com.yan.stockreview.entity.SimPosition;
import com.yan.stockreview.entity.SimReport;
import com.yan.stockreview.market.GoldQuoteClient;
import com.yan.stockreview.repository.SimAccountRepository;
import com.yan.stockreview.repository.SimOrderRepository;
import com.yan.stockreview.repository.SimPositionRepository;
import com.yan.stockreview.repository.SimReportRepository;
import com.yan.stockreview.util.TradingCalendar;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 积存金模拟盘的账户与查询。
 *
 * <p><b>为什么单独开一个账户，而不是和股票共用 10 万</b>：
 * 两个品种的资金性质完全不同——股票满仓/空仓是主动仓位决策，积存金更像「攒克数」的长期储蓄；
 * 混在一个账户里，股票一满仓就把积存金的钱挪走了，两边的收益率都无法解释。
 * 所以积存金账户有自己的 10 万本金、自己的现金、自己的克数持仓和自己的一套成交记录。
 *
 * <p>账户类型用 {@link SimAccount#KIND_GOLD} 标记；它不参与选池、不跑 30 分钟决策，
 * 也不能用它的用户名登录（创建时写入的是随机密码，只允许已登录的股票账户来操作）。
 */
@Service
public class SimGoldService {

    private static final Logger log = LoggerFactory.getLogger(SimGoldService.class);

    /** 积存金持仓在模拟盘里的统一代码 */
    public static final String GOLD_NAME = "积存金（上海金 Au(T+D)）";

    /** 银行积存金交易时间：周一至周五 9:10–22:30（工行/建行公开规则一致） */
    private static final LocalTime SESSION_START = LocalTime.of(9, 10);
    private static final LocalTime SESSION_END = LocalTime.of(22, 30);

    private final SimAccountRepository accountRepo;
    private final SimPositionRepository positionRepo;
    private final SimOrderRepository orderRepo;
    private final SimReportRepository reportRepo;
    private final GoldQuoteClient goldQuoteClient;

    /** 0 = 不指定，按 kind=GOLD 自动定位 */
    @Value("${sim.gold.account-id:0}")
    private long configuredAccountId;

    @Value("${sim.gold.username:gold}")
    private String username;

    @Value("${sim.gold.initial-capital:100000}")
    private double initialCapital;

    /** 买卖合计点差率（%），默认 0.8：建行 758.4/752.4 一进一出差 6 元 ≈ 0.79% */
    @Value("${sim.gold.spread-pct:0.8}")
    private double spreadPct;

    /** 最小交易单位（克） */
    @Value("${sim.gold.min-gram:1}")
    private double minGram;

    /** 是否按银行交易时间拒绝下单（测试时可关掉） */
    @Value("${sim.gold.session-check:true}")
    private boolean sessionCheck;

    @Value("${sim.gold.enabled:true}")
    private boolean goldEnabled;

    /** 账户解析结果缓存；账户不会被删除重建，缓存安全 */
    private volatile Long resolvedAccountId;

    public SimGoldService(SimAccountRepository accountRepo,
                          SimPositionRepository positionRepo,
                          SimOrderRepository orderRepo,
                          SimReportRepository reportRepo,
                          GoldQuoteClient goldQuoteClient) {
        this.accountRepo = accountRepo;
        this.positionRepo = positionRepo;
        this.orderRepo = orderRepo;
        this.reportRepo = reportRepo;
        this.goldQuoteClient = goldQuoteClient;
    }

    /** 积存金功能是否开启 */
    public boolean enabled() {
        return goldEnabled;
    }

    // ---------- 账户 ----------

    /**
     * 取积存金账户；不存在就创建（初始资金默认 10 万，与股票账户完全独立）。
     */
    public SimAccount account() {
        Long cached = resolvedAccountId;
        if (cached != null) {
            SimAccount a = accountRepo.findById(cached).orElse(null);
            if (a != null) {
                return a;
            }
        }
        synchronized (this) {
            SimAccount a = findConfiguredAccount();
            if (a == null) {
                a = resolveExisting();
            }
            if (a == null) {
                a = createAccount();
            }
            resolvedAccountId = a.getId();
            return a;
        }
    }

    /** 账户 id（接口与定时任务都走这里，避免各处自己猜 1 号账户） */
    public Long accountId() {
        return account().getId();
    }

    /** 启动时调用：确保账户存在，尽早暴露配置错误 */
    public void ensureAccount() {
        SimAccount a = account();
        log.info("积存金模拟账户就绪：id={} 初始资金 {} 元（与股票模拟盘独立）", a.getId(), nz(a.getInitialCapital()));
    }

    private SimAccount findConfiguredAccount() {
        if (configuredAccountId <= 0) {
            return null;
        }
        SimAccount a = accountRepo.findById(configuredAccountId).orElse(null);
        if (a == null) {
            log.warn("sim.gold.account-id={} 不存在，改为按类型自动定位积存金账户", configuredAccountId);
            return null;
        }
        if (!a.isGold()) {
            // 防止把股票账户当积存金账户用：那会把股票本金和克数持仓混在一起，且无法回滚
            throw new IllegalStateException("sim.gold.account-id=" + configuredAccountId
                    + " 指向的不是积存金账户，请改成 0 让系统自动定位");
        }
        return a;
    }

    private SimAccount resolveExisting() {
        return accountRepo.findFirstByKindOrderByIdAsc(SimAccount.KIND_GOLD).orElse(null);
    }

    private SimAccount createAccount() {
        // 用户名被占（比如用户自己建过同名账户）时加后缀，不能因为重名启动失败
        String name = username == null || username.isBlank() ? "gold" : username.trim();
        String candidate = name;
        int suffix = 1;
        while (accountRepo.existsByUsername(candidate)) {
            candidate = name + "-" + (++suffix);
        }
        SimAccount a = new SimAccount();
        a.setUsername(candidate);
        String salt = PasswordHasher.newSalt();
        a.setSalt(salt);
        // 随机密码：这个账户不用于登录，只允许登录后的股票账户操作，避免被当成普通账户登进去
        a.setPasswordHash(PasswordHasher.hash(UUID.randomUUID().toString(), salt));
        a.setDisplayName("积存金模拟账户");
        a.setKind(SimAccount.KIND_GOLD);
        a.setInitialCapital(initialCapital);
        a.setCash(initialCapital);
        SimAccount saved = accountRepo.save(a);
        log.info("已创建积存金模拟账户：{}（id={}，初始资金 {} 元）", saved.getUsername(), saved.getId(), initialCapital);
        return saved;
    }

    // ---------- 行情与交易时段 ----------

    /** 上海金参考价；失败返回 null（调用方按「取不到行情」处理，不编价格） */
    public QuoteSnapshot quote() {
        return goldQuoteClient.fetchGoldQuote();
    }

    /** 是否在银行积存金交易时段（周一至周五 9:10–22:30，非上金所交易日除外） */
    public boolean inSession(LocalDateTime now) {
        if (!TradingCalendar.isTradingDay(now.toLocalDate())) {
            return false;
        }
        LocalTime t = now.toLocalTime();
        return !t.isBefore(SESSION_START) && !t.isAfter(SESSION_END);
    }

    public boolean sessionCheck() {
        return sessionCheck;
    }

    public String sessionText() {
        return "周一至周五 9:10–22:30（非上海黄金交易所交易日除外）";
    }

    public double spreadPct() {
        return spreadPct;
    }

    public double minGram() {
        return minGram;
    }

    // ---------- 概览 ----------

    public Map<String, Object> overview() {
        SimAccount account = account();
        Long id = account.getId();
        QuoteSnapshot q = quote();
        SimPosition pos = positionRepo.findByAccountIdAndCode(id, AShareRules.GOLD_CODE).orElse(null);
        double quotePrice = q != null && q.price() != null && q.price() > 0 ? q.price() : 0;
        double grams = pos == null ? 0 : nz(pos.getShares());
        double costAmount = pos == null ? 0 : nz(pos.getCostAmount());
        double costPrice = pos == null ? 0 : nz(pos.getCostPrice());
        // 行情拿不到时用成本价兜底：页面照常显示，但会标记 quoteOk=false，不假装有实时价
        double price = quotePrice > 0 ? quotePrice : costPrice;
        double positionValue = round2(price * grams);
        double cash = nz(account.getCash());
        double totalAsset = round2(cash + positionValue);
        double initial = nz(account.getInitialCapital());
        double floatingPnl = round2(positionValue - costAmount);

        List<SimReport> recent = reportRepo.findByAccountIdOrderByReportDateDesc(id, PageRequest.of(0, 1));
        double prevAsset = recent.isEmpty() ? initial : nz(recent.get(0).getTotalAsset());
        double dayPnl = round2(totalAsset - prevAsset);

        List<SimOrder> todayOrders = orderRepo
                .findByAccountIdAndTradeDateOrderByTradeTimeAsc(id, LocalDate.now());
        double todayBuy = 0;
        double todaySell = 0;
        double todaySpread = 0;
        for (SimOrder o : todayOrders) {
            if ("BUY".equals(o.getDirection())) {
                todayBuy += nz(o.getShares());
            } else {
                todaySell += nz(o.getShares());
            }
            todaySpread += nz(o.getTotalFee());
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", goldEnabled);
        m.put("accountId", id);
        m.put("initialCapital", round2(initial));
        m.put("cash", round2(cash));
        m.put("grams", round4(grams));
        m.put("availableGrams", pos == null ? 0 : round4(nz(pos.getAvailableShares())));
        m.put("costPrice", round4(costPrice));
        m.put("costAmount", round2(costAmount));
        m.put("price", price > 0 ? round2(price) : null);
        m.put("quoteOk", quotePrice > 0);
        m.put("goldPctChange", q != null ? q.pctChange() : null);
        m.put("positionValue", positionValue);
        m.put("totalAsset", totalAsset);
        m.put("floatingPnl", floatingPnl);
        m.put("floatingPnlPct", costAmount > 0 ? round2(floatingPnl / costAmount * 100) : 0);
        m.put("realizedPnl", round2(nz(orderRepo.sumRealizedPnl(id))));
        m.put("totalPnl", round2(totalAsset - initial));
        m.put("totalReturnPct", initial > 0 ? round2((totalAsset / initial - 1) * 100) : 0);
        m.put("dayPnl", dayPnl);
        m.put("dayPnlPct", prevAsset > 0 ? round2(dayPnl / prevAsset * 100) : 0);
        m.put("positionPct", totalAsset > 0 ? round2(positionValue / totalAsset * 100) : 0);
        m.put("todayBuyGrams", round4(todayBuy));
        m.put("todaySellGrams", round4(todaySell));
        m.put("todaySpreadCost", round2(todaySpread));
        m.put("todayOrderCount", todayOrders.size());
        m.put("inSession", inSession(LocalDateTime.now()));
        m.put("sessionText", sessionText());
        m.put("sessionCheck", sessionCheck);
        m.put("spreadPct", spreadPct);
        m.put("minGram", minGram);
        m.put("serverTime", LocalDateTime.now().toString());
        m.put("todaysOrders", orderRows(todayOrders));
        return m;
    }

    /** 成交记录（date 为空时取最近 limit 笔） */
    public List<SimOrder> orders(LocalDate date, int limit) {
        Long id = accountId();
        if (date != null) {
            return orderRepo.findByAccountIdAndTradeDateOrderByTradeTimeAsc(id, date);
        }
        return orderRepo.findByAccountIdOrderByTradeTimeDesc(id, PageRequest.of(0, Math.min(Math.max(limit, 1), 500)));
    }

    /** 把订单转成前端直接渲染的行（积存金用「克」而不是「股」） */
    public List<Map<String, Object>> orderRows(List<SimOrder> orders) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (SimOrder o : orders) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", o.getId());
            m.put("time", o.getTradeTime() == null ? null : o.getTradeTime().toString());
            m.put("direction", o.getDirection());
            m.put("fillPrice", o.getFillPrice());
            m.put("grams", round4(nz(o.getShares())));
            m.put("amount", o.getAmount());
            m.put("spreadCost", o.getTotalFee());
            m.put("netCashFlow", o.getNetCashFlow());
            m.put("realizedPnl", o.getRealizedPnl());
            m.put("cashAfter", o.getCashAfter());
            m.put("totalAssetAfter", o.getTotalAssetAfter());
            m.put("codeValueAfter", o.getCodeValueAfter());
            m.put("codePctAfter", o.getCodePctAfter());
            m.put("positionPctAfter", o.getPositionPctAfter());
            m.put("source", o.getSource());
            m.put("note", o.getNote());
            rows.add(m);
        }
        return rows;
    }

    // ---------- 重置 ----------

    /**
     * 重置积存金账户：清空克数持仓、成交、报告，现金恢复 10 万。
     *
     * <p>只动积存金账户自己的数据，<b>不碰股票模拟盘</b>——两边是独立的实验场，
     * 重置一边不能把另一边的历史一起抹掉。
     */
    @Transactional
    public double reset() {
        SimAccount account = account();
        Long id = account.getId();
        List<SimPosition> positions = positionRepo.findByAccountIdOrderByCodeAsc(id);
        List<SimOrder> orders = orderRepo.findByAccountIdAndTradeDateGreaterThanEqualOrderByTradeTimeDesc(
                id, LocalDate.of(2000, 1, 1));
        List<SimReport> reports = reportRepo.findByAccountIdOrderByReportDateAsc(id);
        positionRepo.deleteAll(positions);
        orderRepo.deleteAll(orders);
        reportRepo.deleteAll(reports);
        positionRepo.flush();
        account.setCash(account.getInitialCapital());
        account.setSettledOn(null);
        accountRepo.save(account);
        log.info("积存金模拟盘已重置 account={} 持仓{} 订单{} 报告{}",
                id, positions.size(), orders.size(), reports.size());
        return nz(account.getInitialCapital());
    }

    // ---------- 小工具 ----------

    static double nz(Double v) {
        return v == null ? 0 : v;
    }

    static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
