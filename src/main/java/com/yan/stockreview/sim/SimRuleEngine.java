package com.yan.stockreview.sim;

import com.yan.stockreview.dto.KlineBar;
import com.yan.stockreview.dto.SignalPoint;
import com.yan.stockreview.strategy.IndicatorEngine;
import java.util.ArrayList;
import java.util.List;

/**
 * 规则策略：把「6 因子共振 + 趋势门 + 分歧日过滤」这套自有打法，压缩成盘中可调用的判断。
 *
 * <p>与 {@link com.yan.stockreview.strategy.StrategyEngine} 的关系：
 * 那边是给「复盘/回测」用的，逐根 K 线扫全历史、算全部指标、还跑逐笔模拟；
 * 这里只回答一个问题——<b>「当下这一刻，这只票该不该动」</b>。
 * 所以只取最后一根 K 线的状态，不做历史扫描，速度快几十倍，才撑得住 30 分钟一轮。
 *
 * <p>六个零件的定义严格对齐你的方法（{@code MY_STEADY} / {@code MY_ULTRA}）：
 * 双均线、MACD、RSI、布林、突破、量价，每个零件各投一票多或空，≥2 票同向才算信号。
 * 超稳健版再加趋势门：MA20 > MA60 且收盘 > MA20 才允许建仓。
 */
public final class SimRuleEngine {

    /** 6 因子共振的最小票数 */
    public static final int MIN_RESONANCE = 2;

    /** 分歧日阈值：振幅 > 8% 且实体 < 2% */
    public static final double DIVERGENCE_AMP = 8.0;
    public static final double DIVERGENCE_BODY = 2.0;

    private SimRuleEngine() {}

    /**
     * 单只票的即时判断结果。
     *
     * @param buyVotes   投多的零件数
     * @param sellVotes  投空的零件数
     * @param bullNames  投多零件名
     * @param bearNames  投空零件名
     * @param trendGate  趋势门是否通过（MA20>MA60 且收盘>MA20）
     * @param divergence 是否分歧日
     * @param signal     BUY / SELL / HOLD
     * @param detail     一行说明，喂给 AI 或直接展示
     * @param close      最新收盘/现价
     * @param ma20       MA20
     * @param ma60       MA60
     * @param atr        ATR（用于定止损）
     * @param skipReason 未发出 BUY 时的归因（分歧日/趋势门/差一票/无共振）；
     *                   BUY 时为 null。由 {@link #evaluate} 在分支判定处同源计算，
     *                   调用方直接读取，不允许再写一份「映射」
     */
    public record Verdict(
            int buyVotes, int sellVotes,
            List<String> bullNames, List<String> bearNames,
            boolean trendGate, boolean divergence,
            String signal, String detail,
            double close, double ma20, double ma60, double atr,
            SkipAttribution.Reason skipReason
    ) {}

    /**
     * 对一只票做即时判断。
     *
     * @param bars 日 K（至少 60 根，最后一根是当前/最近交易日）
     */
    public static Verdict evaluate(List<KlineBar> bars) {
        if (bars == null || bars.size() < 60) {
            return null;
        }
        int n = bars.size();
        int i = n - 1;
        double[] close = IndicatorEngine.closes(bars);
        double[] vol = IndicatorEngine.volumes(bars);
        double[] ma5 = IndicatorEngine.sma(close, 5);
        double[] ma20 = IndicatorEngine.sma(close, 20);
        double[] ma60 = IndicatorEngine.sma(close, 60);
        double[] volMa20 = IndicatorEngine.sma(vol, 20);
        double[] rsi = IndicatorEngine.rsi(close, 14);
        IndicatorEngine.MacdSeries macd = IndicatorEngine.macd(close);
        IndicatorEngine.BollSeries boll = IndicatorEngine.boll(close, 20, 2);

        List<String> bull = new ArrayList<>();
        List<String> bear = new ArrayList<>();

        // 零件 1：双均线（MA5 vs MA20）
        if (valid(ma5[i]) && valid(ma20[i])) {
            if (ma5[i] > ma20[i]) {
                bull.add("双均线");
            } else {
                bear.add("双均线");
            }
        }
        // 零件 2：MACD（DIF vs DEA）
        if (valid(macd.dif()[i]) && valid(macd.dea()[i])) {
            if (macd.dif()[i] > macd.dea()[i]) {
                bull.add("MACD");
            } else {
                bear.add("MACD");
            }
        }
        // 零件 3：RSI（50 上下）
        if (valid(rsi[i])) {
            if (rsi[i] > 50) {
                bull.add("RSI");
            } else {
                bear.add("RSI");
            }
        }
        // 零件 4：布林（中轨上下）
        if (valid(boll.mid()[i])) {
            if (close[i] > boll.mid()[i]) {
                bull.add("布林");
            } else {
                bear.add("布林");
            }
        }
        // 零件 5：突破（贴近 20 日新高/新低）
        if (i >= 20) {
            double hi = maxOf(close, i - 20, i - 1);
            double lo = minOf(close, i - 20, i - 1);
            if (close[i] >= hi * 0.98) {
                bull.add("突破");
            } else if (close[i] <= lo * 1.02) {
                bear.add("突破");
            }
        }
        // 零件 6：量价（放量红 K / 放量绿 K）
        if (valid(volMa20[i]) && volMa20[i] > 0) {
            boolean heavy = vol[i] > volMa20[i] * 1.5;
            boolean red = bars.get(i).close() >= bars.get(i).open();
            if (heavy && red) {
                bull.add("量价");
            } else if (heavy && !red) {
                bear.add("量价");
            }
        }

        boolean gate = valid(ma20[i]) && valid(ma60[i]) && ma20[i] > ma60[i] && close[i] > ma20[i];
        boolean divergence = isDivergenceDay(bars, i);
        double atr = atr(bars, 14);

        String signal;
        String detail;
        if (bull.size() >= MIN_RESONANCE && gate && !divergence) {
            signal = "BUY";
            detail = bull.size() + "零件共振（" + String.join("/", bull) + "）+ 趋势门通过";
        } else if (bull.size() >= MIN_RESONANCE && divergence) {
            signal = "HOLD";
            detail = bull.size() + "零件共振，但今天是分歧日（振幅>8%且实体<2%），纪律不建仓";
        } else if (bull.size() >= MIN_RESONANCE && !gate) {
            signal = "HOLD";
            detail = bull.size() + "零件共振，但趋势门未过（需 MA20>MA60 且收盘>MA20）";
        } else if (bear.size() >= MIN_RESONANCE) {
            signal = "SELL";
            detail = bear.size() + "零件转空（" + String.join("/", bear) + "）";
        } else {
            signal = "HOLD";
            detail = "多" + bull.size() + "票 / 空" + bear.size() + "票，未达共振门槛";
        }

        return new Verdict(bull.size(), bear.size(), bull, bear, gate, divergence, signal, detail,
                close[i], ma20[i], ma60[i], atr,
                "BUY".equals(signal) ? null : skipReason(bull.size(), gate, divergence));
    }

    /**
     * 「未发 BUY」的归因计算。唯一的真相源：只被 {@link #evaluate} 调用，
     * 输入与分支判定完全相同（buyVotes / trendGate / divergence），
     * 因此不存在「第二份必须保持一致的分支顺序」——以前那个会静默漂移的
     * 映射副本已经删除。
     *
     * <p>包级可见，是为了让测试能直接守住这套映射，而不必构造 60 根 K 线
     * 去跑完整 evaluate。
     */
    static SkipAttribution.Reason skipReason(int buyVotes, boolean trendGate, boolean divergence) {
        if (buyVotes >= MIN_RESONANCE && divergence) {
            return SkipAttribution.Reason.DIVERGENCE;
        }
        if (buyVotes >= MIN_RESONANCE && !trendGate) {
            return SkipAttribution.Reason.TREND_GATE;
        }
        if (buyVotes == MIN_RESONANCE - 1) {
            return SkipAttribution.Reason.NEAR_MISS;
        }
        return SkipAttribution.Reason.NO_RESONANCE;
    }

    /** 分歧日判定：振幅 > 8% 且实体 < 2% */
    public static boolean isDivergenceDay(List<KlineBar> bars, int i) {
        KlineBar b = bars.get(i);
        double prevClose = i > 0 ? bars.get(i - 1).close() : b.open();
        if (!(prevClose > 0)) {
            return false;
        }
        double amp = (b.high() - b.low()) / prevClose * 100;
        double body = Math.abs(b.close() - b.open()) / prevClose * 100;
        return amp > DIVERGENCE_AMP && body < DIVERGENCE_BODY;
    }

    /** ATR（14 日），用于按波动率定止损距离 */
    public static double atr(List<KlineBar> bars, int period) {
        if (bars == null || bars.size() < period + 1) {
            return 0;
        }
        double sum = 0;
        int count = 0;
        for (int i = bars.size() - period; i < bars.size(); i++) {
            KlineBar cur = bars.get(i);
            double prevClose = bars.get(i - 1).close();
            double tr = Math.max(cur.high() - cur.low(),
                    Math.max(Math.abs(cur.high() - prevClose), Math.abs(cur.low() - prevClose)));
            sum += tr;
            count++;
        }
        return count > 0 ? sum / count : 0;
    }

    /**
     * 止损价：-8% 与 2×ATR 取更近的那个（更严格）。
     *
     * <p>为什么取更近：-8% 是纪律底线，但高波动票 2×ATR 可能远小于 8%，先被打掉；
     * 低波动票 2×ATR 又可能远大于 8%，等于放大亏损。取更近的，才既守住纪律又不被日常波动扫出。
     */
    public static double stopPrice(double price, double atr) {
        double pctStop = price * 0.92;
        if (!(atr > 0)) {
            return pctStop;
        }
        double atrStop = price - 2 * atr;
        return Math.max(pctStop, atrStop);
    }

    private static boolean valid(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    private static double maxOf(double[] arr, int from, int to) {
        double max = Double.NEGATIVE_INFINITY;
        for (int i = Math.max(from, 0); i <= to && i < arr.length; i++) {
            max = Math.max(max, arr[i]);
        }
        return max == Double.NEGATIVE_INFINITY ? 0 : max;
    }

    private static double minOf(double[] arr, int from, int to) {
        double min = Double.POSITIVE_INFINITY;
        for (int i = Math.max(from, 0); i <= to && i < arr.length; i++) {
            min = Math.min(min, arr[i]);
        }
        return min == Double.POSITIVE_INFINITY ? 0 : min;
    }
}
