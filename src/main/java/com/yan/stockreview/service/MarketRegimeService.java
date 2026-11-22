package com.yan.stockreview.service;

import com.yan.stockreview.dto.KlineBar;
import com.yan.stockreview.market.QuoteClient;
import com.yan.stockreview.strategy.MarketRegime;
import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 周期和环境汇总：主看沪深300 日 K（已有基准缓存），另取 5 个指数做风格对照。
 *
 * <p>准确性相关的几个约定：
 * <ul>
 *   <li>风格不是「创业板 vs 沪深300」两选一，而是拆成「大小盘」和「成长价值」两个维度，
 *       分别用 沪深300−中证500、创业板指−上证50 的 20 日涨跌幅之差来判定，合成九宫格标签。</li>
 *   <li>指数日 K 只读缓存（{@code peekKline}），缺了就在后台补拉，不让接口等网络；
 *       补到之前对应行显示「暂缺」，不硬编一个默认值。</li>
 *   <li>返回 {@code freshness}：最新 K 线是不是当天的，缺几个交易日。前端会明确标出来，
 *       避免拿上周的数据当成今天的判断。</li>
 *   <li>返回 {@code reasons}：每条结论都能对回具体的数字，方便自己复核。</li>
 * </ul>
 */
@Service
public class MarketRegimeService {

    private static final Logger log = LoggerFactory.getLogger(MarketRegimeService.class);

    private static final String SH_SECID = "1.000001";
    private static final String CYB_SECID = "0.399006";
    private static final String SZ50_SECID = "1.000016";
    private static final String ZZ500_SECID = "1.000905";
    private static final String ZZ1000_SECID = "1.000852";

    /** 风格对照用的指数，顺序即前端表格顺序。 */
    private static final List<IndexDef> STYLE_INDICES = List.of(
            new IndexDef("沪深300", BenchmarkService.BENCH_SECID),
            new IndexDef("上证50", SZ50_SECID),
            new IndexDef("中证500", ZZ500_SECID),
            new IndexDef("中证1000", ZZ1000_SECID),
            new IndexDef("创业板指", CYB_SECID),
            new IndexDef("上证指数", SH_SECID));

    private final BenchmarkService benchmarkService;
    private final QuoteClient quoteClient;
    private final ExecutorService indexLoader = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "index-kline-loader");
        t.setDaemon(true);
        return t;
    });
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    public MarketRegimeService(BenchmarkService benchmarkService, QuoteClient quoteClient) {
        this.benchmarkService = benchmarkService;
        this.quoteClient = quoteClient;
    }

    public Map<String, Object> summary() {
        return summary(LocalDateTime.now());
    }

    /** 便于单测/回放指定时间。 */
    Map<String, Object> summary(LocalDateTime now) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<KlineBar> hs300 = benchmarkService.bars();
        MarketRegime.Snapshot snap = MarketRegime.of(hs300, now);
        out.put("index", BenchmarkService.BENCH_NAME);
        out.put("secid", BenchmarkService.BENCH_SECID);
        if (snap == null) {
            out.put("ok", false);
            out.put("error", hs300 == null || hs300.isEmpty()
                    ? (benchmarkService.lastError() == null ? "沪深300 日K还没拉到" : benchmarkService.lastError())
                    : "沪深300 日K不足 21 根，算不出均线环境");
            out.put("disclaimer", "对照用，不是买卖建议。");
            return out;
        }
        out.put("ok", true);
        out.put("date", snap.date());
        out.put("bars", snap.bars());
        out.put("close", snap.close());
        out.put("ma20", snap.ma20());
        out.put("ma60", snap.ma60());
        out.put("distMa20Pct", snap.distMa20Pct());
        out.put("distMa60Pct", snap.distMa60Pct());
        out.put("ma20Slope5", snap.ma20Slope5());
        out.put("ma60Slope20", snap.ma60Slope20());
        out.put("pct5", snap.pct5());
        out.put("pct20", snap.pct20());
        out.put("pct60", snap.pct60());
        out.put("from5", snap.from5());
        out.put("from20", snap.from20());
        out.put("from60", snap.from60());
        out.put("trend", snap.trend());
        out.put("trendLabel", snap.trendLabel());
        out.put("trendNote", snap.trendNote());
        out.put("atrPct", snap.atrPct());
        out.put("atrPctMedian", snap.atrPctMedian());
        out.put("atrPctile", snap.atrPctile());
        out.put("vol", snap.vol());
        out.put("volLabel", snap.volLabel());
        out.put("volumeRatio", snap.volumeRatio());
        out.put("volumeRatio5", snap.volumeRatio5());
        out.put("volume", snap.volume());
        out.put("volumeLabel", snap.volumeLabel());
        out.put("intraday", snap.intraday());
        out.put("sessionProgress", snap.sessionProgress());
        out.put("reasons", snap.reasons());
        out.put("summary", snap.summary());

        // ---------- 数据新鲜度 ----------
        MarketRegime.Freshness fresh = MarketRegime.freshness(snap.date(), now);
        Map<String, Object> freshness = new LinkedHashMap<>();
        freshness.put("dataDate", fresh.dataDate());
        freshness.put("missingTradingDays", fresh.missingTradingDays());
        freshness.put("stale", fresh.stale());
        freshness.put("note", fresh.note());
        freshness.put("serverTime", now.withNano(0).toString());
        freshness.put("intraday", snap.intraday());
        out.put("freshness", freshness);

        // ---------- 指数对照 ----------
        Map<String, MarketRegime.Snapshot> byName = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (IndexDef def : STYLE_INDICES) {
            List<KlineBar> bars = def.secid().equals(BenchmarkService.BENCH_SECID)
                    ? hs300 : indexBars(def.secid());
            MarketRegime.Snapshot s = def.secid().equals(BenchmarkService.BENCH_SECID)
                    ? snap : MarketRegime.of(bars, now);
            byName.put(def.name(), s);
            rows.add(indexRow(def, s, bars));
        }
        out.put("indices", rows);

        Double sh20 = pct20(byName, "上证指数");
        Double cyb20 = pct20(byName, "创业板指");
        Double sz50_20 = pct20(byName, "上证50");
        Double zz500_20 = pct20(byName, "中证500");
        out.put("shPct20", sh20);
        out.put("cybPct20", cyb20);
        out.put("hs300Pct20", snap.pct20());

        Double sizeDiff = sub(snap.pct20(), zz500_20);
        Double growthDiff = sub(cyb20, sz50_20);
        String size = MarketRegime.sizeLabel(snap.pct20(), zz500_20);
        String growth = MarketRegime.growthLabel(cyb20, sz50_20);
        String label = MarketRegime.gridLabel(size, growth);

        Map<String, Object> style = new LinkedHashMap<>();
        style.put("label", label);
        style.put("size", size);
        style.put("growth", growth);
        style.put("sizeDiff", sizeDiff);
        style.put("growthDiff", growthDiff);
        style.put("sizeBasis", "沪深300 − 中证500（20日涨跌幅之差）");
        style.put("growthBasis", "创业板指 − 上证50（20日涨跌幅之差）");
        style.put("threshold", MarketRegime.STYLE_DIFF_PCT);
        out.put("style", style);
        out.put("styleLabel", label);
        out.put("styleNote", styleNote(size, growth, sizeDiff, growthDiff));

        out.put("disclaimer",
                "周期看 5/20/60 个交易日涨跌；环境看收盘相对 MA20/MA60、ATR 相对前 60 个交易日中位、"
                        + "5 日均量相对前 20 日均量。对照用，不是买卖建议。");
        return out;
    }

    private static Map<String, Object> indexRow(IndexDef def, MarketRegime.Snapshot s,
                                                List<KlineBar> bars) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", def.name());
        row.put("secid", def.secid());
        if (s == null) {
            row.put("ok", false);
            row.put("note", bars == null || bars.isEmpty() ? "日K未就绪" : "日K不足 21 根");
            return row;
        }
        row.put("ok", true);
        row.put("date", s.date());
        row.put("close", s.close());
        row.put("pct5", s.pct5());
        row.put("pct20", s.pct20());
        row.put("pct60", s.pct60());
        row.put("distMa20Pct", s.distMa20Pct());
        row.put("trend", s.trend());
        row.put("trendLabel", s.trendLabel());
        return row;
    }

    private static Double pct20(Map<String, MarketRegime.Snapshot> byName, String name) {
        MarketRegime.Snapshot s = byName.get(name);
        return s == null ? null : s.pct20();
    }

    private static Double sub(Double a, Double b) {
        if (a == null || b == null) {
            return null;
        }
        return Math.round((a - b) * 100) / 100.0;
    }

    private static String styleNote(String size, String growth, Double sizeDiff, Double growthDiff) {
        List<String> bits = new ArrayList<>();
        if (sizeDiff != null) {
            bits.add("大盘/小盘 " + signed(sizeDiff) + "（" + size + "）");
        }
        if (growthDiff != null) {
            bits.add("成长/价值 " + signed(growthDiff) + "（" + growth + "）");
        }
        if (bits.isEmpty()) {
            return null;
        }
        return String.join("；", bits) + "；差值为 20 日涨跌幅之差，绝对值 < "
                + MarketRegime.STYLE_DIFF_PCT + " 个百分点算风格接近。";
    }

    /**
     * 只读缓存；缺了就在后台补拉，本次先返回空。这样接口不会被 6 个指数的网络抖动拖住。
     */
    private List<KlineBar> indexBars(String secid) {
        List<KlineBar> cached = quoteClient.peekKline(secid);
        if (cached != null && cached.size() >= 35) {
            return cached;
        }
        if (inFlight.add(secid)) {
            indexLoader.submit(() -> {
                try {
                    quoteClient.fetchKline(secid, 180);
                } catch (Exception ex) {
                    log.warn("指数 {} 日K后台补拉失败：{}", secid, ex.getMessage());
                } finally {
                    inFlight.remove(secid);
                }
            });
        }
        return cached == null ? List.of() : cached;
    }

    private static String signed(Double v) {
        if (v == null) {
            return "—";
        }
        return (v > 0 ? "+" : "") + v + " 个百分点";
    }

    @PreDestroy
    void shutdown() {
        indexLoader.shutdownNow();
    }

    private record IndexDef(String name, String secid) {}
}
