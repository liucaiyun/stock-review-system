package com.yan.stockreview.strategy;

import com.yan.stockreview.dto.KlineBar;
import com.yan.stockreview.util.TradingCalendar;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 把日 K 收成「周期涨跌 + 趋势/波动/量能环境」。规则写死在这里，方便对照和单测。
 *
 * <p>口径（改动这里就要同步改单测）：
 * <ul>
 *   <li><b>周期</b>：{@code N日涨跌 = 今收 / N 个交易日前收盘 - 1}，N=5/20/60，即跨 N 个交易日间隔。</li>
 *   <li><b>趋势</b>：收盘 vs MA20、MA20 vs MA60 两两组合，四种状态；另给 MA20/MA60 斜率看方向。</li>
 *   <li><b>波动</b>：当日 ATR% 对比<b>前 60 个交易日</b>（不含当日）的 ATR% 中位——基准里含当日会把
 *       自己算进基准，持续高波动时永远判不出「放大」。</li>
 *   <li><b>量能</b>：5 日均量 对比 前 20 个完整交易日均量。单日量比噪声太大（尾盘一笔大单就翻倍），
 *       所以分级用 5 日平滑值，单日值只作为参考字段返回。</li>
 *   <li><b>盘中</b>：如果最后一根 K 线就是今天且还在交易时段，当日成交量按已交易时间比例折算成全天，
 *       否则上午十点看永远是「缩量」。</li>
 * </ul>
 *
 * <p>这是复盘对照，不是买卖建议：沪深300 在 MA20 上方对超跌反转曾经是负贡献。
 */
public final class MarketRegime {

    /** ATR 周期 */
    public static final int ATR_PERIOD = 14;
    /** 波动基准窗口：前 60 个交易日（不含当日） */
    public static final int VOL_LOOKBACK = 60;
    /** 量能基准天数 */
    public static final int VOL_MA_DAYS = 20;
    /** 量能平滑天数 */
    public static final int VOL_SMOOTH_DAYS = 5;

    /** 波动基准最少样本数，少于此数宁可返回「未知」也不硬判 */
    public static final int MIN_BASELINE = 20;

    /** 当日 ATR% / 基准中位 ≥ 此值 → 波动放大 */
    public static final double VOL_HIGH_RATIO = 1.25;
    /** 当日 ATR% / 基准中位 ≤ 此值 → 波动收缩 */
    public static final double VOL_LOW_RATIO = 0.80;
    /** 5 日均量 / 20 日均量 ≥ 此值 → 放量 */
    public static final double VOLUME_HEAVY_RATIO = 1.15;
    /** 5 日均量 / 20 日均量 ≤ 此值 → 缩量 */
    public static final double VOLUME_LIGHT_RATIO = 0.85;
    /** 20 日涨跌幅之差达到该百分点才算风格切换，否则算接近 */
    public static final double STYLE_DIFF_PCT = 2.0;

    /** 连续竞价时段：上午 9:30–11:30、下午 13:00–15:00，共 240 分钟 */
    private static final LocalTime AM_OPEN = LocalTime.of(9, 30);
    private static final LocalTime AM_CLOSE = LocalTime.of(11, 30);
    private static final LocalTime PM_OPEN = LocalTime.of(13, 0);
    private static final LocalTime PM_CLOSE = LocalTime.of(15, 0);
    /** 收盘后多久认为当日日 K 已定型（留出收盘集合竞价 + 数据源落地时间） */
    private static final LocalTime SETTLED = LocalTime.of(15, 10);
    private static final DateTimeFormatter BASIC_DATE = DateTimeFormatter.BASIC_ISO_DATE;

    private MarketRegime() {}

    public record Snapshot(
            String date,
            int bars,
            Double close,
            Double ma20,
            Double ma60,
            Double distMa20Pct,
            Double distMa60Pct,
            Double ma20Slope5,
            Double ma60Slope20,
            Double pct5,
            Double pct20,
            Double pct60,
            String from5,
            String from20,
            String from60,
            String trend,
            String trendLabel,
            String trendNote,
            Double atrPct,
            Double atrPctMedian,
            Double atrPctile,
            String vol,
            String volLabel,
            Double volumeRatio,
            Double volumeRatio5,
            String volume,
            String volumeLabel,
            boolean intraday,
            Double sessionProgress,
            List<String> reasons,
            String summary
    ) {}

    /** 数据新鲜度：最后一根 K 线是不是「该有的那根」。 */
    public record Freshness(String dataDate, int missingTradingDays, boolean stale, String note) {}

    public static Snapshot of(List<KlineBar> bars) {
        return of(bars, LocalDateTime.now());
    }

    /** 便于单测注入时间：盘中判定依赖 now。 */
    public static Snapshot of(List<KlineBar> bars, LocalDateTime now) {
        List<KlineBar> clean = normalize(bars);
        if (clean.size() < 21) {
            return null;
        }
        int n = clean.size();
        int i = n - 1;
        double[] close = IndicatorEngine.closes(clean);
        double[] vol = IndicatorEngine.volumes(clean);
        double last = close[i];

        double ma20raw = mean(close, i, 20);
        double ma60raw = mean(close, i, 60);
        Double ma20v = ma20raw > 0 ? round2(ma20raw) : null;
        Double ma60v = ma60raw > 0 ? round2(ma60raw) : null;

        Double distMa20 = ma20v != null ? round2((last - ma20raw) / ma20raw * 100) : null;
        Double distMa60 = ma60v != null ? round2((last - ma60raw) / ma60raw * 100) : null;
        Double ma20Slope5 = slope(close, i, 20, 5);
        Double ma60Slope20 = slope(close, i, 60, 20);

        String trend;
        String trendLabel;
        String trendNote;
        if (ma20v != null && ma60v != null) {
            boolean above20 = last > ma20raw;
            boolean ma20Above60 = ma20raw > ma60raw;
            if (above20 && ma20Above60) {
                trend = "BULL";
                trendLabel = "多头";
                trendNote = "收盘在 MA20 上方，且 MA20 在 MA60 上方（均线多头排列）";
            } else if (!above20 && ma20Above60) {
                trend = "PULLBACK";
                trendLabel = "多头回撤";
                trendNote = "收盘跌破 MA20，但 MA20 仍在 MA60 上方（上升趋势中的回撤）";
            } else if (!above20) {
                trend = "BEAR";
                trendLabel = "空头";
                trendNote = "收盘在 MA20 下方，且 MA20 在 MA60 下方（均线空头排列）";
            } else {
                trend = "BOUNCE";
                trendLabel = "空头反弹";
                trendNote = "收盘回到 MA20 上方，但 MA20 仍在 MA60 下方（下跌趋势中的反弹）";
            }
            if (ma20Slope5 != null) {
                trendNote += "；MA20 近 5 日 " + fmtPct(ma20Slope5);
            }
        } else if (ma20v != null) {
            trend = last > ma20raw ? "ABOVE20" : "BELOW20";
            trendLabel = last > ma20raw ? "站上MA20" : "跌破MA20";
            trendNote = "日 K 不足 60 根，只用 MA20 判断方向";
        } else {
            trend = "NA";
            trendLabel = "均线不足";
            trendNote = "日 K 太少，算不出均线";
        }

        // ---------- 波动：当日 ATR% vs 前 60 个交易日 ATR% 中位 ----------
        double[] atr = IndicatorEngine.atr(clean, ATR_PERIOD);
        Double atrPct = null;
        if (isFinite(atr[i]) && last > 0) {
            atrPct = round2(atr[i] / last * 100);
        }
        List<Double> baseline = atrBaseline(atr, close, i);
        Double atrMed = baseline.size() < MIN_BASELINE ? null : round2(median(baseline));
        Double atrPctile = null;
        if (atrPct != null && atrMed != null) {
            int below = 0;
            for (double v : baseline) {
                if (v <= atrPct) {
                    below++;
                }
            }
            atrPctile = round2(below * 100.0 / baseline.size());
        }
        String volLevel;
        String volLabel;
        if (atrPct == null || atrMed == null || atrMed <= 0) {
            volLevel = "NA";
            volLabel = "波动未知";
        } else if (atrPct > atrMed * VOL_HIGH_RATIO) {
            volLevel = "HIGH";
            volLabel = "波动放大";
        } else if (atrPct < atrMed * VOL_LOW_RATIO) {
            volLevel = "LOW";
            volLabel = "波动收缩";
        } else {
            volLevel = "MID";
            volLabel = "波动正常";
        }

        // ---------- 量能：5 日均量 vs 前 20 个完整交易日均量 ----------
        LocalDate today = now.toLocalDate();
        LocalDate lastDate = parseDate(clean.get(i).date());
        // 只有「今天本身是交易日」才谈得上盘中折算，节假日不必折算
        boolean tradingDayToday = TradingCalendar.isTradingDay(today);
        double progress = sessionProgress(now.toLocalTime());
        boolean intraday = tradingDayToday && lastDate != null && lastDate.equals(today)
                && progress > 0 && progress < 1;
        double effProgress = intraday ? Math.max(0.05, Math.min(1.0, progress)) : 1.0;

        double baseVol = mean(vol, i - 1, VOL_MA_DAYS);
        Double volRatio = null;
        if (isFinite(baseVol) && baseVol > 0 && isFinite(vol[i]) && vol[i] >= 0) {
            volRatio = round2(vol[i] / effProgress / baseVol);
        }
        Double volRatio5 = null;
        double sum5 = 0;
        int cnt5 = 0;
        for (int p = Math.max(0, i - VOL_SMOOTH_DAYS + 1); p <= i; p++) {
            double v = p == i ? vol[p] / effProgress : vol[p];
            if (isFinite(v) && v >= 0) {
                sum5 += v;
                cnt5++;
            }
        }
        if (cnt5 == VOL_SMOOTH_DAYS && isFinite(baseVol) && baseVol > 0) {
            volRatio5 = round2(sum5 / cnt5 / baseVol);
        }
        Double judgeRatio = volRatio5 != null ? volRatio5 : volRatio;
        String volume;
        String volumeLabel;
        if (judgeRatio == null) {
            volume = "NA";
            volumeLabel = "量能未知";
        } else if (judgeRatio >= VOLUME_HEAVY_RATIO) {
            volume = "HEAVY";
            volumeLabel = "放量";
        } else if (judgeRatio <= VOLUME_LIGHT_RATIO) {
            volume = "LIGHT";
            volumeLabel = "缩量";
        } else {
            volume = "NORMAL";
            volumeLabel = "量能正常";
        }

        // ---------- 周期 ----------
        Double p5 = ret(close, 5);
        Double p20 = ret(close, 20);
        Double p60 = ret(close, 60);
        String from5 = dateAgo(clean, i, 5);
        String from20 = dateAgo(clean, i, 20);
        String from60 = dateAgo(clean, i, 60);

        List<String> reasons = buildReasons(last, ma20raw, ma60raw, ma20Slope5, ma60Slope20,
                atrPct, atrMed, atrPctile, volLevel, volRatio5, volRatio, volume, intraday);

        String summary = buildSummary(trendLabel, volLabel, volumeLabel, p5, p20, p60, distMa20);
        return new Snapshot(
                clean.get(i).date(),
                n,
                round2(last),
                ma20v,
                ma60v,
                distMa20,
                distMa60,
                ma20Slope5,
                ma60Slope20,
                p5,
                p20,
                p60,
                from5,
                from20,
                from60,
                trend,
                trendLabel,
                trendNote,
                atrPct,
                atrMed,
                atrPctile,
                volLevel,
                volLabel,
                volRatio,
                volRatio5,
                volume,
                volumeLabel,
                intraday,
                intraday ? round2(effProgress) : null,
                reasons,
                summary);
    }

    /**
     * 数据新鲜度判定。
     *
     * <p>按「应该已经有几根 K 线」来算：数一数最后一根 K 线之后到今天的<b>工作日</b>个数；
     * 如果今天还没收盘（15:10 前），今天这根可能本来就没定型，减 1 不算缺。
     * 这样周一早上拿到周五的 K 线不会误报，周一收盘后还停在周五就会明确提示。
     */
    public static Freshness freshness(String dataDate, LocalDateTime now) {
        LocalDate last = parseDate(dataDate);
        if (last == null) {
            return new Freshness(dataDate, 0, false, null);
        }
        // 用交易日历算「之后还该有几个交易日」，节假日/周末不算缺
        LocalDate today = now.toLocalDate();
        int missing = TradingCalendar.countTradingDaysAfter(last, today);
        if (!TradingCalendar.todayBarExpected(now)) {
            // 今天这根本来就还没定型（非交易日 / 未收盘 / 刚收盘还没落地），不算缺
            missing = Math.max(0, missing - (TradingCalendar.isTradingDay(today) ? 1 : 0));
        }
        boolean stale = missing >= 1;
        String note = null;
        if (stale) {
            LocalDate expected = TradingCalendar.expectedLastDataDate(now);
            note = "最新日K是 " + dataDate + "，应更新到 " + expected
                    + "（缺 " + missing + " 个交易日），环境判断可能已过期";
        }
        return new Freshness(dataDate, missing, stale, note);
    }

    /** 沪深300 近20日 vs 创业板近20日：成长占优 / 大盘占优 / 差不多。保留给旧调用与单测。 */
    public static String styleLabel(Double csi20, Double chiNext20) {
        if (csi20 == null || chiNext20 == null) {
            return null;
        }
        double diff = chiNext20 - csi20;
        if (diff >= STYLE_DIFF_PCT) {
            return "成长占优";
        }
        if (diff <= -STYLE_DIFF_PCT) {
            return "大盘占优";
        }
        return "风格接近";
    }

    /** 大小盘：沪深300 − 中证500（20 日涨跌幅之差，正 = 大盘占优）。 */
    public static String sizeLabel(Double hs300Pct20, Double zz500Pct20) {
        if (hs300Pct20 == null || zz500Pct20 == null) {
            return null;
        }
        double diff = hs300Pct20 - zz500Pct20;
        if (diff >= STYLE_DIFF_PCT) {
            return "大盘占优";
        }
        if (diff <= -STYLE_DIFF_PCT) {
            return "小盘占优";
        }
        return "大小盘接近";
    }

    /** 成长价值：创业板指 − 上证50（20 日涨跌幅之差，正 = 成长占优）。 */
    public static String growthLabel(Double cybPct20, Double sz50Pct20) {
        if (cybPct20 == null || sz50Pct20 == null) {
            return null;
        }
        double diff = cybPct20 - sz50Pct20;
        if (diff >= STYLE_DIFF_PCT) {
            return "成长占优";
        }
        if (diff <= -STYLE_DIFF_PCT) {
            return "价值占优";
        }
        return "成长价值接近";
    }

    /** 把「大小盘」和「成长价值」两个维度合成一个标签，例如「小盘成长占优」。 */
    public static String gridLabel(String size, String growth) {
        if (size == null && growth == null) {
            return null;
        }
        String sizeWord = null;
        if ("大盘占优".equals(size)) {
            sizeWord = "大盘";
        } else if ("小盘占优".equals(size)) {
            sizeWord = "小盘";
        }
        String growthWord = null;
        if ("成长占优".equals(growth)) {
            growthWord = "成长";
        } else if ("价值占优".equals(growth)) {
            growthWord = "价值";
        }
        if (sizeWord != null && growthWord != null) {
            return sizeWord + growthWord + "占优";
        }
        if (sizeWord != null) {
            return sizeWord + "占优";
        }
        if (growthWord != null) {
            return growthWord + "占优";
        }
        return "风格均衡";
    }

    static Double ret(double[] close, int days) {
        int i = close.length - 1;
        int j = i - days;
        if (days <= 0 || j < 0 || close[j] <= 0) {
            return null;
        }
        return round2((close[i] / close[j] - 1) * 100);
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 清洗：丢掉空行/零价/NaN，按日期升序，同日期重复只留最后一根。
     * 数据源偶尔会把最新一根重复推送，或者顺序反过来，不清洗会让 MA / 涨跌幅全错。
     */
    static List<KlineBar> normalize(List<KlineBar> bars) {
        if (bars == null || bars.isEmpty()) {
            return List.of();
        }
        List<KlineBar> copy = new ArrayList<>(bars.size());
        for (KlineBar b : bars) {
            if (b == null || b.date() == null || b.date().isBlank()) {
                continue;
            }
            if (!isFinite(b.close()) || b.close() <= 0) {
                continue;
            }
            copy.add(b);
        }
        copy.sort(Comparator.comparing(KlineBar::date));
        List<KlineBar> out = new ArrayList<>(copy.size());
        for (KlineBar b : copy) {
            int last = out.size() - 1;
            if (last >= 0 && out.get(last).date().equals(b.date())) {
                out.set(last, b);
            } else {
                out.add(b);
            }
        }
        return out;
    }

    /** 前 {@link #VOL_LOOKBACK} 个交易日（不含当日）的 ATR%。 */
    private static List<Double> atrBaseline(double[] atr, double[] close, int last) {
        List<Double> vals = new ArrayList<>();
        int to = last - 1;
        int from = Math.max(ATR_PERIOD, to - VOL_LOOKBACK + 1);
        for (int i = from; i <= to; i++) {
            if (isFinite(atr[i]) && isFinite(close[i]) && close[i] > 0) {
                vals.add(atr[i] / close[i] * 100);
            }
        }
        vals.sort(Double::compare);
        return vals;
    }

    /** 简单均线：以 end 结尾、长度 period 的均值；样本不足返回 NaN。 */
    static double mean(double[] src, int end, int period) {
        if (end - period + 1 < 0) {
            return Double.NaN;
        }
        double sum = 0;
        for (int i = end - period + 1; i <= end; i++) {
            if (!isFinite(src[i])) {
                return Double.NaN;
            }
            sum += src[i];
        }
        return sum / period;
    }

    /** 均线斜率：当前 period 均线相对 lag 天前的变化（%）。 */
    private static Double slope(double[] close, int last, int period, int lag) {
        double now = mean(close, last, period);
        double before = mean(close, last - lag, period);
        if (!isFinite(now) || !isFinite(before) || before <= 0) {
            return null;
        }
        return round2((now / before - 1) * 100);
    }

    private static double median(List<Double> sorted) {
        int size = sorted.size();
        int mid = size / 2;
        return size % 2 == 0 ? (sorted.get(mid - 1) + sorted.get(mid)) / 2 : sorted.get(mid);
    }

    private static String dateAgo(List<KlineBar> bars, int last, int days) {
        int j = last - days;
        return j >= 0 ? bars.get(j).date() : null;
    }

    private static List<String> buildReasons(double last, double ma20, double ma60,
                                             Double ma20Slope5, Double ma60Slope20,
                                             Double atrPct, Double atrMed, Double atrPctile,
                                             String volLevel, Double volRatio5, Double volRatio,
                                             String volume, boolean intraday) {
        List<String> out = new ArrayList<>();
        if (isFinite(ma20) && ma20 > 0) {
            StringBuilder sb = new StringBuilder();
            sb.append("收盘 ").append(fmtNum(last)).append("，MA20 ").append(fmtNum(ma20))
                    .append("（").append(fmtPct((last - ma20) / ma20 * 100)).append("）");
            if (isFinite(ma60) && ma60 > 0) {
                sb.append("，MA60 ").append(fmtNum(ma60))
                        .append("（").append(fmtPct((last - ma60) / ma60 * 100)).append("）");
            }
            out.add(sb.toString());
        }
        if (isFinite(ma20) && isFinite(ma60) && ma60 > 0) {
            StringBuilder sb = new StringBuilder();
            double spread = (ma20 - ma60) / ma60 * 100;
            sb.append("MA20 ").append(ma20 > ma60 ? "高于" : "低于").append(" MA60 ")
                    .append(fmtPct(spread));
            if (ma20Slope5 != null) {
                sb.append("；MA20 近 5 日 ").append(fmtPct(ma20Slope5));
            }
            if (ma60Slope20 != null) {
                sb.append("；MA60 近 20 日 ").append(fmtPct(ma60Slope20));
            }
            out.add(sb.toString());
        }
        if (atrPct != null && atrMed != null) {
            StringBuilder sb = new StringBuilder();
            sb.append("ATR ").append(fmtNum(atrPct)).append("% / 前60日中位 ")
                    .append(fmtNum(atrMed)).append("%（").append(fmtNum(atrPct / atrMed))
                    .append(" 倍");
            if (atrPctile != null) {
                sb.append("，历史分位 ").append(fmtNum(atrPctile)).append("%");
            }
            sb.append("）→ ").append(volLabelOf(volLevel));
            out.add(sb.toString());
        }
        if (volRatio5 != null) {
            StringBuilder sb = new StringBuilder();
            sb.append("5日均量 ").append(fmtNum(volRatio5)).append(" × 前20日均量");
            if (volRatio != null) {
                sb.append("（今日 ").append(fmtNum(volRatio)).append(" ×）");
            }
            sb.append(" → ").append(volumeLabelOf(volume));
            if (intraday) {
                sb.append("；今日按已交易时间折算成全天");
            }
            out.add(sb.toString());
        }
        return out;
    }

    private static String volLabelOf(String volLevel) {
        return switch (volLevel) {
            case "HIGH" -> "波动放大";
            case "LOW" -> "波动收缩";
            case "MID" -> "波动正常";
            default -> "波动未知";
        };
    }

    private static String volumeLabelOf(String volume) {
        return switch (volume) {
            case "HEAVY" -> "放量";
            case "LIGHT" -> "缩量";
            case "NORMAL" -> "量能正常";
            default -> "量能未知";
        };
    }

    private static String buildSummary(String trend, String vol, String volume,
                                       Double p5, Double p20, Double p60, Double distMa20) {
        StringBuilder sb = new StringBuilder();
        sb.append("环境：").append(trend).append("，").append(vol).append("，").append(volume).append("。");
        sb.append("周期：");
        sb.append("5日 ").append(fmtPct(p5)).append("，");
        sb.append("20日 ").append(fmtPct(p20)).append("，");
        sb.append("60日 ").append(fmtPct(p60)).append("。");
        if (distMa20 != null) {
            sb.append("现价距 MA20 ").append(fmtPct(distMa20)).append("。");
        }
        sb.append("只供复盘对照，不是买卖建议。");
        return sb.toString();
    }

    /** 当日已交易时间占全天的比例（0~1）。 */
    static double sessionProgress(LocalTime t) {
        if (!t.isAfter(AM_OPEN)) {
            return 0;
        }
        if (t.isBefore(AM_CLOSE)) {
            return Duration.between(AM_OPEN, t).toMinutes() / 240.0;
        }
        if (t.isBefore(PM_OPEN)) {
            return 0.5;
        }
        if (t.isBefore(PM_CLOSE)) {
            return (120 + Duration.between(PM_OPEN, t).toMinutes()) / 240.0;
        }
        return 1;
    }

    static LocalDate parseDate(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String t = s.trim();
        try {
            return LocalDate.parse(t);
        } catch (DateTimeParseException ignored) {
            // 有些数据源给 20261109
        }
        try {
            return LocalDate.parse(t, BASIC_DATE);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static String fmtPct(Double v) {
        if (v == null || !isFinite(v)) {
            return "—";
        }
        return (v > 0 ? "+" : "") + round2(v) + "%";
    }

    private static String fmtNum(double v) {
        if (!isFinite(v)) {
            return "—";
        }
        double r = round2(v);
        return r == 0 ? "0" : String.valueOf(r);
    }

    private static boolean isFinite(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
