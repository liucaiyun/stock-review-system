package com.yan.stockreview.strategy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yan.stockreview.dto.KlineBar;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class MarketRegimeTest {

    @Test
    void tooShortReturnsNull() {
        assertNull(MarketRegime.of(flat(10, 100, 1)));
    }

    @Test
    void risingSeriesIsBullWithPositiveHorizons() {
        List<KlineBar> bars = rising(80, 80, 1);
        MarketRegime.Snapshot s = MarketRegime.of(bars);
        assertNotNull(s);
        assertEquals("BULL", s.trend());
        assertEquals("多头", s.trendLabel());
        assertTrue(s.pct5() > 0);
        assertTrue(s.pct20() > 0);
        assertTrue(s.pct60() > 0);
        assertTrue(s.distMa20Pct() > 0);
        assertEquals(5.0, MarketRegime.ret(new double[] {100, 101, 102, 103, 104, 105}, 5), 0.01);
    }

    @Test
    void fallingSeriesIsBear() {
        List<KlineBar> bars = falling(80, 180, 1);
        MarketRegime.Snapshot s = MarketRegime.of(bars);
        assertNotNull(s);
        assertEquals("BEAR", s.trend());
        assertTrue(s.pct20() < 0);
        assertTrue(s.distMa20Pct() < 0);
    }

    @Test
    void pullbackAfterUptrend() {
        List<KlineBar> bars = rising(70, 80, 1);
        // 最近 8 根跌破短均，但 MA20 仍高于 MA60
        for (int i = bars.size() - 8; i < bars.size(); i++) {
            bars.set(i, bar(i, 100));
        }
        MarketRegime.Snapshot s = MarketRegime.of(bars);
        assertNotNull(s);
        assertEquals("PULLBACK", s.trend());
    }

    @Test
    void styleComparesChiNextVsHs300() {
        assertEquals("成长占优", MarketRegime.styleLabel(1.0, 4.0));
        assertEquals("大盘占优", MarketRegime.styleLabel(3.0, 0.5));
        assertEquals("风格接近", MarketRegime.styleLabel(1.0, 1.5));
        assertNull(MarketRegime.styleLabel(null, 2.0));
    }

    @Test
    void styleSplitsSizeAndGrowth() {
        // 大小盘：沪深300 − 中证500
        assertEquals("大盘占优", MarketRegime.sizeLabel(3.0, 0.5));
        assertEquals("小盘占优", MarketRegime.sizeLabel(-1.0, 3.0));
        assertEquals("大小盘接近", MarketRegime.sizeLabel(1.0, 0.0));
        // 成长价值：创业板指 − 上证50
        assertEquals("成长占优", MarketRegime.growthLabel(5.0, 1.0));
        assertEquals("价值占优", MarketRegime.growthLabel(0.0, 4.0));
        assertEquals("成长价值接近", MarketRegime.growthLabel(2.0, 1.0));
        // 九宫格合成
        assertEquals("小盘成长占优", MarketRegime.gridLabel("小盘占优", "成长占优"));
        assertEquals("大盘价值占优", MarketRegime.gridLabel("大盘占优", "价值占优"));
        assertEquals("大盘占优", MarketRegime.gridLabel("大盘占优", "成长价值接近"));
        assertEquals("风格均衡", MarketRegime.gridLabel("大小盘接近", "成长价值接近"));
        assertNull(MarketRegime.gridLabel(null, null));
    }

    @Test
    void normalizeSortsByDateAndKeepsLastDuplicate() {
        List<KlineBar> raw = new ArrayList<>();
        raw.add(bar(2, 102));
        raw.add(bar(0, 100));
        raw.add(bar(1, 101));
        raw.add(bar(0, 99));   // 同日期重复，数据源后推的覆盖先推的
        raw.add(null);
        raw.add(new KlineBar("D003", 0, 0, 0, 0, 0, 0, 0, 0)); // 零价脏数据
        List<KlineBar> clean = MarketRegime.normalize(raw);
        assertEquals(3, clean.size());
        assertEquals("D000", clean.get(0).date());
        assertEquals(99.0, clean.get(0).close(), 1e-9);
        assertEquals("D002", clean.get(2).date());
    }

    @Test
    void singleDayVolumeSpikeIsSmoothedOut() {
        // 前 20 日均量 1000，今天 1500：单日量比 1.5（旧口径算放量），5 日平滑后 1.1（正常）
        List<KlineBar> bars = new ArrayList<>();
        for (int i = 0; i < 70; i++) {
            double vol = i == 69 ? 1500 : 1000;
            bars.add(new KlineBar(date(i), 100, 100, 100.4, 99.6, vol, 0, 0, 0));
        }
        MarketRegime.Snapshot s = MarketRegime.of(bars);
        assertNotNull(s);
        assertEquals(1.5, s.volumeRatio(), 0.02);
        assertEquals(1.1, s.volumeRatio5(), 0.02);
        assertEquals("NORMAL", s.volume());
    }

    @Test
    void sustainedVolumeExpansionIsHeavy() {
        List<KlineBar> bars = new ArrayList<>();
        for (int i = 0; i < 70; i++) {
            double vol = i >= 65 ? 1500 : 1000;
            bars.add(new KlineBar(date(i), 100, 100, 100.4, 99.6, vol, 0, 0, 0));
        }
        MarketRegime.Snapshot s = MarketRegime.of(bars);
        assertNotNull(s);
        assertEquals("HEAVY", s.volume());
        assertEquals("放量", s.volumeLabel());
    }

    @Test
    void intradayVolumeIsAnnualized() {
        LocalDate day = LocalDate.of(2026, 11, 9); // 周一
        List<KlineBar> bars = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            // 今天 10:30 只走完 25% 的交易时间，成交量只有 250
            double vol = i == 39 ? 250 : 1000;
            bars.add(new KlineBar(day.minusDays(39 - i).toString(), 100, 100, 100.4, 99.6, vol, 0, 0, 0));
        }
        MarketRegime.Snapshot s = MarketRegime.of(bars, LocalDateTime.of(2026, 11, 9, 10, 30));
        assertNotNull(s);
        assertTrue(s.intraday());
        assertEquals(0.25, s.sessionProgress(), 0.01);
        assertEquals(1.0, s.volumeRatio(), 0.02);
        assertEquals("NORMAL", s.volume());
    }

    @Test
    void sessionProgressFollowsTradingHours() {
        assertEquals(0.0, MarketRegime.sessionProgress(java.time.LocalTime.of(9, 0)), 1e-9);
        assertEquals(0.25, MarketRegime.sessionProgress(java.time.LocalTime.of(10, 30)), 1e-9);
        assertEquals(0.5, MarketRegime.sessionProgress(java.time.LocalTime.of(12, 0)), 1e-9);
        assertEquals(0.75, MarketRegime.sessionProgress(java.time.LocalTime.of(14, 0)), 1e-9);
        assertEquals(1.0, MarketRegime.sessionProgress(java.time.LocalTime.of(15, 30)), 1e-9);
    }

    @Test
    void freshnessToleratesMondayMorningButFlagsMissingDay() {
        // 周一早上拿到周五的K线是正常的（今天这根还没定型）
        MarketRegime.Freshness morning = MarketRegime.freshness("2026-11-06",
                LocalDateTime.of(2026, 11, 9, 9, 30));
        assertEquals(0, morning.missingTradingDays());
        assertFalse(morning.stale());

        // 周一收盘后还停在周五 → 明确提示数据过期
        MarketRegime.Freshness afterClose = MarketRegime.freshness("2026-11-06",
                LocalDateTime.of(2026, 11, 9, 16, 0));
        assertEquals(1, afterClose.missingTradingDays());
        assertTrue(afterClose.stale());
        assertNotNull(afterClose.note());

        // 周末：周五的K线就是最新的一根
        assertFalse(MarketRegime.freshness("2026-11-06",
                LocalDateTime.of(2026, 11, 7, 20, 0)).stale());
        // 日期解析不出来时不误报
        assertFalse(MarketRegime.freshness("D069", LocalDateTime.now()).stale());
    }

    @Test
    void freshnessDoesNotCryWolfDuringHolidays() {
        // 国庆假期中（10/3）：大陆股市整周休市，停在 9/30 的 K 线完全正常
        MarketRegime.Freshness inHoliday = MarketRegime.freshness("2026-09-30",
                LocalDateTime.of(2026, 10, 3, 20, 0));
        assertEquals(0, inHoliday.missingTradingDays());
        assertFalse(inHoliday.stale());

        // 假期最后一天 10/7 也一样
        assertFalse(MarketRegime.freshness("2026-09-30",
                LocalDateTime.of(2026, 10, 7, 22, 0)).stale());

        // 节后开市当天 10/8 收盘后仍停在 9/30 → 才该提示
        MarketRegime.Freshness afterReopen = MarketRegime.freshness("2026-09-30",
                LocalDateTime.of(2026, 10, 8, 18, 0));
        assertEquals(1, afterReopen.missingTradingDays());
        assertTrue(afterReopen.stale());

        // 春节假期：2/17 停在 2/13 不报警
        assertFalse(MarketRegime.freshness("2026-02-13",
                LocalDateTime.of(2026, 2, 17, 12, 0)).stale());
    }

    @Test
    void horizonsUseTradingDayOffsets() {
        double[] close = new double[61];
        java.util.Arrays.fill(close, 100);
        close[55] = 90;    // 5 个交易日前（i-5，不是 i-6）
        close[60] = 108;   // 今天
        assertEquals(20.0, MarketRegime.ret(close, 5), 0.01);
        // 样本不够时返回 null，不能拿第一根糊弄
        assertNull(MarketRegime.ret(new double[] {100, 101, 102}, 5));
        assertNull(MarketRegime.ret(close, 0));
    }

    @Test
    void highRangeMarksHighVol() {
        List<KlineBar> quiet = flat(70, 100, 0.3);
        MarketRegime.Snapshot q = MarketRegime.of(quiet);
        List<KlineBar> wild = flat(70, 100, 0.3);
        wild.set(69, new KlineBar("D069", 100, 100, 110, 90, 1000, 0, 0, 0));
        MarketRegime.Snapshot w = MarketRegime.of(wild);
        assertNotNull(q);
        assertNotNull(w);
        assertEquals("MID", q.vol());
        assertEquals("HIGH", w.vol());
    }

    static List<KlineBar> flat(int n, double price, double range) {
        List<KlineBar> bars = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            bars.add(new KlineBar(date(i), price, price, price + range, price - range, 1000, 0, 0, 0));
        }
        return bars;
    }

    static List<KlineBar> rising(int n, double start, double step) {
        List<KlineBar> bars = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            bars.add(bar(i, start + i * step));
        }
        return bars;
    }

    static List<KlineBar> falling(int n, double start, double step) {
        List<KlineBar> bars = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            bars.add(bar(i, start - i * step));
        }
        return bars;
    }

    static KlineBar bar(int i, double px) {
        return new KlineBar(date(i), px, px, px + 0.4, px - 0.4, 1000, 0, 0, 0);
    }

    static String date(int i) {
        return String.format("D%03d", i);
    }
}
