package com.yan.stockreview.service;

import com.yan.stockreview.dto.QuoteSnapshot;
import com.yan.stockreview.entity.DisciplineEvent;
import com.yan.stockreview.entity.TradeRecord;
import com.yan.stockreview.entity.WatchStock;
import com.yan.stockreview.market.QuoteClient;
import com.yan.stockreview.repository.DisciplineEventRepository;
import com.yan.stockreview.repository.TradeRecordRepository;
import com.yan.stockreview.strategy.IndicatorEngine;
import com.yan.stockreview.strategy.StopRules;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.yan.stockreview.util.Decimals;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 止损纪律闭环：破纪律线记事件 → 执行/硬抗/涨回/清仓 → 统计纪律执行率与硬抗结局分布 */
@Service
public class DisciplineService {

    private static final Logger log = LoggerFactory.getLogger(DisciplineService.class);

    /** 默认纪律线幅度：-8%（可按持仓单独覆盖，见 WatchStock.stopPct） */
    public static final double DEFAULT_STOP_PCT = 8.0;

    private final DisciplineEventRepository repository;
    private final WatchlistService watchlistService;
    private final QuoteClient quoteClient;
    private final TradeRecordRepository tradeRecordRepository;

    public DisciplineService(DisciplineEventRepository repository, WatchlistService watchlistService,
                             QuoteClient quoteClient, TradeRecordRepository tradeRecordRepository) {
        this.repository = repository;
        this.watchlistService = watchlistService;
        this.quoteClient = quoteClient;
        this.tradeRecordRepository = tradeRecordRepository;
    }

    public List<DisciplineEvent> list() {
        return repository.findAllByOrderByTriggerDateDescIdDesc();
    }

    public List<DisciplineEvent> openEvents() {
        return repository.findByStatusOrderByTriggerDateDesc("OPEN");
    }

    /**
     * 扫描全部持仓：
     * 破线且无 OPEN、且不是「同一轮硬抗仍在线下」→ 新建事件；
     * 破线已有 OPEN 事件 → 保持；
     * 涨回线上 → 标 RECOVERED；
     * 持仓已清零但事件未处理 → 标 CLOSED_POS。
     */
    public Map<String, Object> scan() {
        List<WatchStock> holdings = watchlistService.list();
        Map<String, QuoteSnapshot> quotes = new HashMap<>();
        List<String> secids = holdings.stream().map(WatchStock::getSecid).filter(s -> s != null && !s.isBlank()).toList();
        if (!secids.isEmpty()) {
            try {
                for (QuoteSnapshot q : quoteClient.fetchQuotes(secids)) {
                    if (q != null && q.code() != null) {
                        quotes.put(q.code(), q);
                    }
                }
            } catch (Exception ex) {
                // 行情拉取失败不能静默跳过：纪律扫描漏扫比误报更危险
                log.warn("纪律扫描拉取行情失败，本次可能漏扫：{}", ex.getMessage());
            }
        }
        int created = 0;
        int recovered = 0;
        int closed = 0;
        Set<String> holdingCodes = holdings.stream()
                .filter(s -> s.getShares() != null && s.getShares() > 0)
                .map(WatchStock::getCode).collect(Collectors.toSet());
        for (WatchStock s : holdings) {
            boolean holding = s.getShares() != null && s.getShares() > 0 && s.getCostPrice() != null && s.getCostPrice() > 0;
            var open = repository.findFirstByCodeAndStatusOrderByIdDesc(s.getCode(), "OPEN").orElse(null);
            QuoteSnapshot q = quotes.get(s.getCode());
            Double price = q == null ? null : q.price();
            if (holding && price != null) {
                double stopLine = stopLineOf(s);
                if (price < stopLine && open == null) {
                    var last = repository.findFirstByCodeOrderByIdDesc(s.getCode()).orElse(null);
                    if (sameBreach(last, LocalDate.now()) || hardHoldStillBroken(last, price, stopLine)) {
                        continue;
                    }
                    DisciplineEvent ev = new DisciplineEvent();
                    ev.setCode(s.getCode());
                    ev.setName(s.getName());
                    ev.setTriggerDate(LocalDate.now());
                    ev.setTriggerPrice(price);
                    ev.setStopLine(round(stopLine, 3));
                    ev.setCostPrice(s.getCostPrice());
                    repository.save(ev);
                    created++;
                } else if (price >= stopLine && open != null) {
                    finish(open, "RECOVERED", price, "涨回纪律线上方，未执行止损");
                    recovered++;
                }
            }
        }
        // 已清仓但仍 OPEN 的事件 → 清仓了结
        for (DisciplineEvent ev : repository.findByStatusOrderByTriggerDateDesc("OPEN")) {
            if (!holdingCodes.contains(ev.getCode())) {
                QuoteSnapshot q = quotes.get(ev.getCode());
                finish(ev, "CLOSED_POS", q == null ? null : q.price(), "持仓已清零，按清仓了结");
                closed++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created", created);
        out.put("recovered", recovered);
        out.put("closed", closed);
        out.put("open", repository.countByStatus("OPEN"));
        return out;
    }

    /** 同一天已经记过破线（不论当时点了执行还是硬抗），不再开新事件。 */
    private static boolean sameBreach(DisciplineEvent last, LocalDate today) {
        return last != null && today.equals(last.getTriggerDate());
    }

    /** 选择硬抗后仍在线下：这是同一轮破线，不能再开一条把执行率洗白。 */
    private static boolean hardHoldStillBroken(DisciplineEvent last, double price, double stopLine) {
        return last != null && "IGNORED".equals(last.getStatus()) && price < stopLine;
    }

    /** 手动处理：EXECUTED=执行了止损 / IGNORED=选择硬抗 */
    @Transactional
    public DisciplineEvent resolve(Long id, String action, String note) {
        DisciplineEvent ev = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("纪律事件不存在"));
        if (!"OPEN".equals(ev.getStatus())) {
            throw new IllegalStateException("该事件已处理（" + statusLabel(ev.getStatus()) + "）");
        }
        String act = action == null ? "" : action.trim().toUpperCase();
        if (!act.equals("EXECUTED") && !act.equals("IGNORED")) {
            throw new IllegalArgumentException("action 只能是 EXECUTED 或 IGNORED");
        }
        Double price = latestPrice(ev.getCode());
        finish(ev, act, price, note);
        return ev;
    }

    private void finish(DisciplineEvent ev, String status, Double resolvedPrice, String note) {
        ev.setStatus(status);
        ev.setResolvedDate(LocalDate.now());
        if (resolvedPrice != null) {
            ev.setResolvedPrice(resolvedPrice);
            if (ev.getTriggerPrice() != null && ev.getTriggerPrice() > 0) {
                // 正数 = 破线后又跌了多少（硬抗代价）
                ev.setExtraLossPct(round((ev.getTriggerPrice() - resolvedPrice) / ev.getTriggerPrice() * 100, 2));
            }
        }
        if (ev.getTriggerDate() != null) {
            ev.setDaysOpen((int) Math.max(0, ChronoUnit.DAYS.between(ev.getTriggerDate(), LocalDate.now())));
        }
        if (note != null && !note.isBlank()) {
            ev.setNote(note);
        }
        repository.save(ev);
    }

    private Double latestPrice(String code) {
        try {
            var stock = watchlistService.resolve(code);
            List<QuoteSnapshot> qs = quoteClient.fetchQuotes(List.of(stock.getSecid()));
            if (!qs.isEmpty()) {
                return qs.get(0).price();
            }
        } catch (Exception ex) {
            log.debug("纪律线取现价失败 code={}: {}", code, ex.getMessage());
        }
        return null;
    }

    /** 纪律线：手填幅度 > 成本−2×ATR > 默认%。 */
    private double stopLineOf(WatchStock s) {
        if (s.getCostPrice() == null || s.getCostPrice() <= 0) {
            return 0;
        }
        Double atr = null;
        if (s.getSecid() != null) {
            var bars = quoteClient.peekKline(s.getSecid());
            if (bars.size() >= StopRules.ATR_PERIOD + 1) {
                double[] a = IndicatorEngine.atr(bars, StopRules.ATR_PERIOD);
                double last = a[a.length - 1];
                if (!Double.isNaN(last) && last > 0) {
                    atr = last;
                }
            }
        }
        boolean etf = "ETF".equals(WatchlistService.effectiveAssetType(s));
        var stop = StopRules.of(s.getCostPrice(), s.getStopPct(), etf, atr);
        return stop == null ? 0 : stop.stopLine();
    }

    /**
     * 待处理（硬抗中）事件的实时代价：现价相对破线时价又跌了多少。
     * 正数 = 硬抗期间继续亏（越扛越亏），负数 = 已经收复一部分。
     */
    public List<Map<String, Object>> openLive() {
        List<DisciplineEvent> open = openEvents();
        if (open.isEmpty()) {
            return List.of();
        }
        Map<String, QuoteSnapshot> quotes = new HashMap<>();
        List<String> secids = new ArrayList<>();
        for (DisciplineEvent ev : open) {
            try {
                var stock = watchlistService.findLocal(ev.getCode());
                if (stock != null && stock.getSecid() != null && !stock.getSecid().isBlank()) {
                    secids.add(stock.getSecid());
                }
            } catch (Exception ex) {
                log.debug("硬抗事件取代码失败 id={}: {}", ev.getId(), ex.getMessage());
            }
        }
        if (!secids.isEmpty()) {
            try {
                for (QuoteSnapshot q : quoteClient.fetchQuotes(secids)) {
                    if (q != null && q.code() != null) {
                        quotes.put(q.code(), q);
                    }
                }
            } catch (Exception ex) {
                log.warn("硬抗实时代价拉取行情失败：{}", ex.getMessage());
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (DisciplineEvent ev : open) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ev.getId());
            m.put("code", ev.getCode());
            m.put("name", ev.getName());
            m.put("triggerDate", ev.getTriggerDate());
            m.put("triggerPrice", ev.getTriggerPrice());
            m.put("stopLine", ev.getStopLine());
            QuoteSnapshot q = quotes.get(ev.getCode());
            Double price = q == null ? null : q.price();
            m.put("currentPrice", price);
            if (price != null && ev.getTriggerPrice() != null && ev.getTriggerPrice() > 0) {
                double live = (ev.getTriggerPrice() - price) / ev.getTriggerPrice() * 100;
                m.put("liveExtraLossPct", round(live, 2));
                m.put("liveExtraLossTrend", live > 0 ? "worse" : "better");
            }
            if (ev.getTriggerDate() != null) {
                m.put("daysHeld", (int) Math.max(0, ChronoUnit.DAYS.between(ev.getTriggerDate(), LocalDate.now())));
            }
            out.add(m);
        }
        return out;
    }

    /** 纪律统计：执行率 = 执行 / (执行 + 硬抗)，另统计硬抗平均多拖几天、多亏几个点 */
    public Map<String, Object> summary() {
        List<DisciplineEvent> all = list();
        long open = 0, executed = 0, ignored = 0, recovered = 0, closedPos = 0;
        int ignoredDaysSum = 0;
        double ignoredLossSum = 0;
        int ignoredLossN = 0;
        int executedDaysSum = 0;
        for (DisciplineEvent ev : all) {
            switch (ev.getStatus()) {
                case "OPEN" -> open++;
                case "EXECUTED" -> {
                    executed++;
                    if (ev.getDaysOpen() != null) {
                        executedDaysSum += ev.getDaysOpen();
                    }
                }
                case "IGNORED" -> {
                    ignored++;
                    if (ev.getDaysOpen() != null) {
                        ignoredDaysSum += ev.getDaysOpen();
                    }
                    if (ev.getExtraLossPct() != null) {
                        ignoredLossSum += ev.getExtraLossPct();
                        ignoredLossN++;
                    }
                }
                case "RECOVERED" -> recovered++;
                case "CLOSED_POS" -> closedPos++;
                default -> {
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", all.size());
        out.put("open", open);
        out.put("executed", executed);
        out.put("ignored", ignored);
        out.put("recovered", recovered);
        out.put("closedPos", closedPos);
        long decided = executed + ignored;
        long denom = decided + open;
        out.put("executeRate", denom == 0 ? null : round(executed * 100.0 / denom, 1));
        out.put("decidedRate", decided == 0 ? null : round(executed * 100.0 / decided, 1));
        out.put("unansweredCount", open);
        int unverified = 0;
        for (DisciplineEvent ev : all) {
            if ("EXECUTED".equals(ev.getStatus()) && !hasMatchingSell(ev)) {
                unverified++;
            }
        }
        out.put("unverifiedExecuted", unverified);
        out.put("verifiedExecuted", Math.max(0, executed - unverified));
        long verifiedDenom = Math.max(0, executed - unverified) + ignored + open;
        out.put("verifiedExecuteRate", verifiedDenom == 0 ? null
                : round(Math.max(0, executed - unverified) * 100.0 / verifiedDenom, 1));
        out.put("avgExecutedDays", executed == 0 ? null : round(executedDaysSum * 1.0 / executed, 1));
        out.put("avgIgnoredDays", ignored == 0 ? null : round(ignoredDaysSum * 1.0 / ignored, 1));
        out.put("avgIgnoredExtraLoss", ignoredLossN == 0 ? null : round(ignoredLossSum / ignoredLossN, 2));
        // 硬抗结局分布：标记硬抗且已了结的事件里，越扛越亏 vs 熬回涨回的比例与幅度
        int worseN = 0, betterN = 0;
        double worseSum = 0, betterSum = 0;
        for (DisciplineEvent ev : all) {
            if (!"IGNORED".equals(ev.getStatus()) || ev.getExtraLossPct() == null) {
                continue;
            }
            double v = ev.getExtraLossPct();
            if (v > 0) {
                worseN++;
                worseSum += v;
            } else {
                betterN++;
                betterSum += v; // 负数 = 收复
            }
        }
        Map<String, Object> hardOutcome = new LinkedHashMap<>();
        hardOutcome.put("resolved", worseN + betterN);
        hardOutcome.put("worseCount", worseN);
        hardOutcome.put("recoverCount", betterN);
        hardOutcome.put("worseRate", (worseN + betterN) == 0 ? null : round(worseN * 100.0 / (worseN + betterN), 1));
        hardOutcome.put("avgWorseLoss", worseN == 0 ? null : round(worseSum / worseN, 2));
        hardOutcome.put("avgRecoverGain", betterN == 0 ? null : round(betterSum / betterN, 2));
        out.put("hardOutcome", hardOutcome);
        return out;
    }

    public static String statusLabel(String status) {
        return switch (status == null ? "" : status) {
            case "OPEN" -> "待处理";
            case "EXECUTED" -> "已执行止损";
            case "IGNORED" -> "选择硬抗";
            case "RECOVERED" -> "涨回线上";
            case "CLOSED_POS" -> "清仓了结";
            default -> status;
        };
    }

    private static double round(double v, int scale) {
        return Decimals.round(v, scale);
    }

    /** 「已执行止损」必须能对上破线日后 7 天内的卖出成交，否则算自报。 */
    private boolean hasMatchingSell(DisciplineEvent ev) {
        if (ev.getCode() == null || ev.getTriggerDate() == null) {
            return false;
        }
        LocalDate from = ev.getTriggerDate();
        LocalDate to = from.plusDays(7);
        for (TradeRecord t : tradeRecordRepository.findByCodeOrderByTradeDateAscIdAsc(ev.getCode())) {
            if (t.getTradeDate() == null || !"sell".equalsIgnoreCase(t.getDirection())) {
                continue;
            }
            if (!t.getTradeDate().isBefore(from) && !t.getTradeDate().isAfter(to)) {
                return true;
            }
        }
        return false;
    }
}
