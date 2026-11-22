package com.yan.stockreview.service;

import com.yan.stockreview.dto.KlineBar;
import com.yan.stockreview.dto.SignalPoint;
import com.yan.stockreview.entity.SignalSnapshot;
import com.yan.stockreview.entity.WatchStock;
import com.yan.stockreview.market.QuoteClient;
import com.yan.stockreview.repository.SignalSnapshotRepository;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 每日信号快照：把「今天算出来的判断」存下来，之后才能验证它准不准。
 *
 * <p>三件事：
 * <ol>
 *   <li>{@link #capture} 把今日复盘算出的信号落库（同一天重复刷新只更新，不重复插入）；</li>
 *   <li>{@link #history} 回看某只股票的历史信号，对照 K 线看「当时喊的到底对不对」；</li>
 *   <li>{@link #outcomeStats} 统计已发生信号的实际结果——次日/5 日涨跌、胜率，
 *       用来区分「策略真有效」和「回测过拟合」。这是唯一不能用回测替代的东西。</li>
 * </ol>
 *
 * <p>刻意<b>不做</b>自动交易建议、不做仓位推荐：只记账、只统计。
 */
@Service
public class SignalSnapshotService {

    private static final Logger log = LoggerFactory.getLogger(SignalSnapshotService.class);

    public static final String DEFAULT_SET = "default";

    /** 信号验证看几个交易日的表现 */
    private static final int FORWARD_SHORT = 1;
    private static final int FORWARD_LONG = 5;

    private final SignalSnapshotRepository repository;
    private final QuoteClient quoteClient;
    private final WatchlistService watchlistService;

    public SignalSnapshotService(SignalSnapshotRepository repository, QuoteClient quoteClient,
                                 WatchlistService watchlistService) {
        this.repository = repository;
        this.quoteClient = quoteClient;
        this.watchlistService = watchlistService;
    }

    /**
     * 落库今日信号。传入的是 {@code watchlistSignals()} 的行数据。
     *
     * <p>失败只记日志、不抛异常：抓行情已经够脆弱了，不能因为记账失败让整个今日复盘打不开。
     *
     * @return 写入/更新的条数
     */
    @Transactional
    public int capture(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (Map<String, Object> row : rows) {
            try {
                if (upsert(row)) {
                    count++;
                }
            } catch (Exception ex) {
                log.warn("信号快照写入失败 code={}：{}", row.get("code"), ex.getMessage());
            }
        }
        return count;
    }

    private boolean upsert(Map<String, Object> row) {
        String code = str(row.get("code"));
        String dateStr = str(row.get("date"));
        if (code == null || dateStr == null) {
            return false;
        }
        LocalDate tradeDate = LocalDate.parse(dateStr);
        SignalSnapshot snap = repository
                .findByTradeDateAndCodeAndStrategySet(tradeDate, code, DEFAULT_SET)
                .orElseGet(SignalSnapshot::new);

        snap.setTradeDate(tradeDate);
        snap.setCode(code);
        snap.setName(str(row.get("name")));
        snap.setStrategySet(DEFAULT_SET);
        snap.setClose(dbl(row.get("close")));
        snap.setPctChange(dbl(row.get("pctChange")));
        snap.setConsensus(str(row.get("consensus")));
        snap.setDivergence(Boolean.TRUE.equals(row.get("divergence")));
        LocalDate today = LocalDate.now();
        snap.setCaptureDate(today);
        // 行情日期落后于判断日期 → 这条判断基于过期行情，滞后天数存下来便于排查
        snap.setLagDays(Math.max(0, (int) java.time.temporal.ChronoUnit.DAYS
                .between(tradeDate, today)));

        @SuppressWarnings("unchecked")
        List<SignalPoint> signals = row.get("signals") instanceof List<?> l
                ? (List<SignalPoint>) l : List.of();
        int buy = 0;
        int sell = 0;
        List<String> hits = new ArrayList<>();
        for (SignalPoint s : signals) {
            if (s == null) {
                continue;
            }
            if ("BUY".equals(s.action())) {
                buy++;
                hits.add(s.strategyName() == null ? s.strategy() : s.strategyName());
            } else if ("SELL".equals(s.action())) {
                sell++;
                hits.add(s.strategyName() == null ? s.strategy() : s.strategyName());
            }
        }
        snap.setBuyCount(buy);
        snap.setSellCount(sell);
        snap.setHitStrategies(hits.isEmpty() ? null : String.join(",", hits));

        fillDerived(snap, code);
        snap.setCreatedAt(LocalDateTime.now());
        repository.save(snap);
        return true;
    }

    /** 补上需要看 K 线才能得到的字段：20 日涨跌、距纪律线幅度。取不到就留空，不编。 */
    private void fillDerived(SignalSnapshot snap, String code) {
        try {
            WatchStock stock = watchlistService.findLocal(code);
            if (stock == null) {
                return;
            }
            List<KlineBar> bars = quoteClient.peekKline(stock.getSecid());
            if (bars != null && bars.size() >= 21 && snap.getClose() != null) {
                double now = snap.getClose();
                double before = bars.get(bars.size() - 21).close();
                if (before > 0) {
                    snap.setPct20(round2((now / before - 1) * 100));
                }
            }
            if (stock.getCostPrice() != null && stock.getCostPrice() > 0 && snap.getClose() != null) {
                double pct = stock.getStopPct() == null ? WatchlistService.DEFAULT_STOP_PCT : stock.getStopPct();
                double stopLine = stock.getCostPrice() * (1 - pct / 100);
                if (stopLine > 0) {
                    snap.setDistStopPct(round2((snap.getClose() - stopLine) / stopLine * 100));
                }
            }
        } catch (Exception ex) {
            log.debug("信号快照派生字段计算失败 code={}：{}", code, ex.getMessage());
        }
    }

    /** 某一天的信号（按买信号数倒序）。 */
    public Map<String, Object> daily(LocalDate date) {
        LocalDate d = date == null ? LocalDate.now() : date;
        List<SignalSnapshot> list = repository.findByTradeDateOrderByBuyCountDescSellCountDesc(d);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", d);
        out.put("rows", list);
        out.put("buyCount", list.stream().filter(s -> "BUY".equals(s.getConsensus())).count());
        out.put("sellCount", list.stream().filter(s -> "SELL".equals(s.getConsensus())).count());
        // 有多少条是拿旧行情算出来的（>0 时页面提示「先刷新行情」）
        long lagged = list.stream().filter(s -> s.getLagDays() != null && s.getLagDays() > 0).count();
        out.put("laggedCount", lagged);
        return out;
    }

    /** 单只股票的历史信号。 */
    public Map<String, Object> history(String code, int limit) {
        int n = Math.min(Math.max(limit, 5), 250);
        List<SignalSnapshot> all = repository.findByCodeOrderByTradeDateDesc(code);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", code);
        out.put("total", all.size());
        out.put("rows", all.subList(0, Math.min(n, all.size())));
        return out;
    }

    /**
     * 信号实际结果统计：把每条已发生的信号和之后的真实走势对上。
     *
     * <p>口径：
     * <ul>
     *   <li>只统计<b>已有后续行情</b>的信号（不足 1 根后续 K 线的不算，避免把今天刚发出的信号
     *       当成「已实现」拉低胜率）；</li>
     *   <li>「次日收益」= 信号日收盘 → 下一交易日收盘，<b>不含手续费</b>：这里衡量的是信号方向
     *       有没有对，不是完整交易盈亏（完整盈亏看策略回测的净胜率）；</li>
     *   <li>BUY 看有没有涨、SELL 看有没有跌，两者都算「判对」。</li>
     * </ul>
     */
    public Map<String, Object> outcomeStats(int lookbackDays) {
        int days = Math.min(Math.max(lookbackDays, 30), 1000);
        LocalDate from = LocalDate.now().minusDays(days);
        List<SignalSnapshot> snaps = repository.findByTradeDateBetweenOrderByTradeDateAsc(from, LocalDate.now());

        Map<String, Counter> byConsensus = new LinkedHashMap<>();
        int evaluated = 0;
        int skipped = 0;
        int lookAheadSkipped = 0;

        for (SignalSnapshot s : snaps) {
            String consensus = s.getConsensus();
            if (consensus == null || "HOLD".equals(consensus)) {
                continue;
            }
            // 前视偏差过滤：判断日期必须不晚于行情日期。
            // 反例——11-11 晚上读磁盘旧缓存（最后一根是 11-09），若照记 tradeDate=11-09，
            // 就会拿 11-10 的涨跌去「验证」一个 11-11 才做出的判断，命中率虚高。
            if (s.getCaptureDate() != null && s.getCaptureDate().isAfter(s.getTradeDate())) {
                lookAheadSkipped++;
                skipped++;
                continue;
            }
            Forward forward = forwardReturns(s.getCode(), s.getTradeDate());
            if (forward == null) {
                skipped++;
                continue;
            }
            evaluated++;
            Counter c = byConsensus.computeIfAbsent(consensus, k -> new Counter());
            c.add(consensus, forward);
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, Counter> e : byConsensus.entrySet()) {
            rows.add(e.getValue().toRow(e.getKey()));
        }
        rows.sort((a, b) -> Long.compare(num(b.get("count")), num(a.get("count"))));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", LocalDate.now());
        out.put("evaluated", evaluated);
        out.put("skipped", skipped);
        out.put("lookAheadSkipped", lookAheadSkipped);
        out.put("rows", rows);
        out.put("note", "次日收益 = 信号日收盘 → 下一交易日收盘，未扣手续费；"
                + "已剔除「判断日期晚于行情日期」的前视偏差记录；"
                + "只衡量方向对错，完整盈亏请看策略回测的净胜率。SELL 判对 = 之后下跌。");
        return out;
    }

    /** 信号日之后的真实收益；数据不足返回 null。 */
    private Forward forwardReturns(String code, LocalDate tradeDate) {
        try {
            WatchStock stock = watchlistService.findLocal(code);
            if (stock == null) {
                return null;
            }
            List<KlineBar> bars = quoteClient.peekKline(stock.getSecid());
            if (bars == null || bars.isEmpty()) {
                return null;
            }
            int idx = -1;
            for (int i = bars.size() - 1; i >= 0; i--) {
                if (tradeDate.toString().equals(bars.get(i).date())) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) {
                return null;
            }
            double base = bars.get(idx).close();
            if (base <= 0) {
                return null;
            }
            Double r1 = idx + FORWARD_SHORT < bars.size()
                    ? round2((bars.get(idx + FORWARD_SHORT).close() / base - 1) * 100) : null;
            Double r5 = idx + FORWARD_LONG < bars.size()
                    ? round2((bars.get(idx + FORWARD_LONG).close() / base - 1) * 100) : null;
            if (r1 == null && r5 == null) {
                return null;
            }
            return new Forward(r1, r5);
        } catch (Exception ex) {
            return null;
        }
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    private static String str(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? null : s;
    }

    private static Double dbl(Object o) {
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        if (o == null) {
            return null;
        }
        try {
            return Double.parseDouble(String.valueOf(o));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }

    private record Forward(Double r1, Double r5) {}

    /** 按结论分组累加，算胜率与平均收益。 */
    private static final class Counter {
        int count;
        int n1;
        int n5;
        int win1;
        int win5;
        double sum1;
        double sum5;

        void add(String consensus, Forward f) {
            boolean bullish = consensus.startsWith("BUY");
            count++;
            if (f.r1() != null) {
                n1++;
                sum1 += f.r1();
                if (bullish ? f.r1() > 0 : f.r1() < 0) {
                    win1++;
                }
            }
            if (f.r5() != null) {
                n5++;
                sum5 += f.r5();
                if (bullish ? f.r5() > 0 : f.r5() < 0) {
                    win5++;
                }
            }
        }

        Map<String, Object> toRow(String consensus) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("consensus", consensus);
            row.put("count", count);
            row.put("nextDaySamples", n1);
            row.put("nextDayHitRate", n1 == 0 ? null : round2(win1 * 100.0 / n1));
            row.put("nextDayAvgReturn", n1 == 0 ? null : round2(sum1 / n1));
            row.put("fiveDaySamples", n5);
            row.put("fiveDayHitRate", n5 == 0 ? null : round2(win5 * 100.0 / n5));
            row.put("fiveDayAvgReturn", n5 == 0 ? null : round2(sum5 / n5));
            return row;
        }
    }

    /** 供定时任务调用：只统计，不落库（落库在 capture）。 */
    public Optional<SignalSnapshot> latestOf(String code) {
        List<SignalSnapshot> list = repository.findByCodeOrderByTradeDateDesc(code);
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }
}
