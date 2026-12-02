package com.yan.stockreview.util;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * A 股交易日历（含法定节假日休市）。
 *
 * <p>为什么必须内置节假日表：只按「周一~周五」判断会在国庆/春节期间出两个错——
 * <ol>
 *   <li>缓存 TTL 全天按「盘中 20 秒」算，整周白打行情源；</li>
 *   <li>数据新鲜度会把假期算成「缺 N 个交易日」，连报 7 天「行情过期」，人就不看这个提示了。</li>
 * </ol>
 *
 * <p>数据来源：上交所「部分节假日休市安排」公告（沪深北一致），逐条抄录，不联网。
 * 覆盖 2024–2026；表外的年份请补 {@link #CLOSED_DAYS}，否则自动退回「只认工作日」的宽松判断。
 * 只记录<b>不是周末</b>的休市日——周末本来就是非交易日，重复记录没有意义。
 */
public final class TradingCalendar {

    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final LocalTime AM_OPEN = LocalTime.of(9, 30);
    private static final LocalTime AM_CLOSE = LocalTime.of(11, 30);
    private static final LocalTime PM_OPEN = LocalTime.of(13, 0);
    private static final LocalTime PM_CLOSE = LocalTime.of(15, 0);

    /** 收盘后多久认为当日行情已定型（留出集合竞价 + 数据源落地） */
    private static final LocalTime SETTLED = LocalTime.of(15, 10);

    /** 有节假日数据的年份区间，用于判断「表里没这年」 */
    private static final int FIRST_YEAR = 2024;
    private static final int LAST_YEAR = 2026;

    /**
     * 法定休市日（仅工作日部分）。来源：
     * <ul>
     *   <li>2024：上证公告〔2023〕/ 2024 年度安排</li>
     *   <li>2025：上证公告〔2024〕38 号</li>
     *   <li>2026：上证公告〔2025〕45 号</li>
     * </ul>
     */
    private static final Set<LocalDate> CLOSED_DAYS = buildClosedDays();

    private TradingCalendar() {}

    private static Set<LocalDate> buildClosedDays() {
        Set<LocalDate> set = new TreeSet<>();
        // ---------- 2024 ----------
        add(set, "2024-01-01");                                   // 元旦
        add(set, "2024-02-09", "2024-02-12", "2024-02-13",
                "2024-02-14", "2024-02-15", "2024-02-16");        // 春节（2/9 周五 起，周末不记）
        add(set, "2024-04-04", "2024-04-05");                     // 清明
        add(set, "2024-05-01", "2024-05-02", "2024-05-03");       // 劳动节
        add(set, "2024-06-10");                                   // 端午
        add(set, "2024-09-16", "2024-09-17");                     // 中秋
        add(set, "2024-10-01", "2024-10-02", "2024-10-03",
                "2024-10-04", "2024-10-07");                      // 国庆

        // ---------- 2025 ----------
        add(set, "2025-01-01");                                   // 元旦
        add(set, "2025-01-28", "2025-01-29", "2025-01-30",
                "2025-01-31", "2025-02-03", "2025-02-04");        // 春节
        add(set, "2025-04-04");                                   // 清明（4/4 周五）
        add(set, "2025-05-01", "2025-05-02", "2025-05-05");       // 劳动节
        add(set, "2025-06-02");                                   // 端午（5/31 周六）
        add(set, "2025-10-01", "2025-10-02", "2025-10-03",
                "2025-10-06", "2025-10-07", "2025-10-08");        // 国庆 + 中秋

        // ---------- 2026 ----------
        add(set, "2026-01-01", "2026-01-02");                     // 元旦（1/3 周六）
        add(set, "2026-02-16", "2026-02-17", "2026-02-18",
                "2026-02-19", "2026-02-20", "2026-02-23");        // 春节（2/15 周日）
        add(set, "2026-04-06");                                   // 清明（4/4 周六，4/5 周日）
        add(set, "2026-05-01", "2026-05-04", "2026-05-05");       // 劳动节（5/2 周六）
        add(set, "2026-06-19");                                   // 端午（6/19 周五）
        add(set, "2026-09-25");                                   // 中秋（9/25 周五）
        add(set, "2026-10-01", "2026-10-02", "2026-10-05",
                "2026-10-06", "2026-10-07");                      // 国庆
        return Set.copyOf(set);
    }

    private static void add(Set<LocalDate> set, String... dates) {
        for (String d : dates) {
            LocalDate date = LocalDate.parse(d, DateTimeFormatter.ISO_LOCAL_DATE);
            // 只收工作日，周末反正不开市
            if (date.getDayOfWeek() != DayOfWeek.SATURDAY
                    && date.getDayOfWeek() != DayOfWeek.SUNDAY) {
                set.add(date);
            }
        }
    }

    /** 是否交易日（周一~周五 且 不在休市表内）。 */
    public static boolean isTradingDay(LocalDate date) {
        if (date == null) {
            return false;
        }
        DayOfWeek day = date.getDayOfWeek();
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) {
            return false;
        }
        return !CLOSED_DAYS.contains(date);
    }

    /** 节假日表是否覆盖该年份；表外年份只能按工作日宽松判断。 */
    public static boolean covered(int year) {
        return year >= FIRST_YEAR && year <= LAST_YEAR;
    }

    public static boolean isTradingNow() {
        return isTrading(LocalDateTime.now(ZONE));
    }

    /** 当前是否处于连续竞价时段（节假日/周末为 false）。 */
    public static boolean isTrading(LocalDateTime now) {
        if (!isTradingDay(now.toLocalDate())) {
            return false;
        }
        LocalTime t = now.toLocalTime();
        return (!t.isBefore(AM_OPEN) && t.isBefore(AM_CLOSE))
                || (!t.isBefore(PM_OPEN) && t.isBefore(PM_CLOSE));
    }

    /**
     * 报价缓存时效：盘中 20 秒；<b>交易日收盘后到次日开盘前</b> 10 分钟；
     * 非交易日（周末/节假日）也给 10 分钟，避免整天空转。
     */
    public static Duration quoteTtl() {
        return isTradingNow() ? Duration.ofSeconds(20) : Duration.ofMinutes(10);
    }

    /** 相对强弱缓存时效：盘中 45 秒，其余 10 分钟。 */
    public static Duration relativeStrengthTtl() {
        return isTradingNow() ? Duration.ofSeconds(45) : Duration.ofMinutes(10);
    }

    /**
     * 日 K 缓存时效：盘中 20 分钟，收盘后 6 小时。
     *
     * <p>盘中的最后一根 K 线是<b>正在生长的当日 bar</b>，用早盘缓存意味着决策依据的
     * 价格和实时报价存在几个小时的时点错配；20 分钟保证 staleness 不超过一轮决策。
     * 收盘后日 K 不再变化，可以长缓存——这是原来固定 6 小时唯一正确的时段。
     */
    public static Duration klineTtl() {
        return isTradingNow() ? Duration.ofMinutes(20) : Duration.ofHours(6);
    }

    /** 从 date 之后的第一个交易日（用于「下一交易日提醒」）。 */
    public static LocalDate nextTradingDay(LocalDate date) {
        LocalDate d = date.plusDays(1);
        for (int i = 0; i < 30; i++) {
            if (isTradingDay(d)) {
                return d;
            }
            d = d.plusDays(1);
        }
        return d;
    }

    /** 不晚于 date 的最近一个交易日（含当日）。 */
    public static LocalDate lastTradingDay(LocalDate date) {
        LocalDate d = date;
        for (int i = 0; i < 30; i++) {
            if (isTradingDay(d)) {
                return d;
            }
            d = d.minusDays(1);
        }
        return d;
    }

    /**
     * 从 from 之后到 to（含）之间有几个交易日。
     *
     * <p>这是判断「日 K 数据是否过期」的核心：假期里 count 应当是 0。
     * 超出覆盖年份的日期退回「只数工作日」，宁可少报也不误报。
     */
    public static int countTradingDaysAfter(LocalDate from, LocalDate to) {
        if (from == null || to == null || !to.isAfter(from)) {
            return 0;
        }
        int count = 0;
        LocalDate d = from.plusDays(1);
        while (!d.isAfter(to) && count < 60) {
            if (isTradingDay(d)) {
                count++;
            }
            d = d.plusDays(1);
        }
        return count;
    }

    /**
     * 今天这根日 K 是否「该出来了」。
     *
     * <p>用来避免早上误报数据过期：交易日 9:30 前、或刚开盘还没收盘，今天的 K 线本来就没有，
     * 此时以「上一个交易日」为基准。15:10 之后则要求当日 K 线已经落地。
     */
    public static boolean todayBarExpected(LocalDateTime now) {
        LocalDate today = now.toLocalDate();
        if (!isTradingDay(today)) {
            return false;
        }
        return !now.toLocalTime().isBefore(SETTLED);
    }

    /** 数据应该更新到哪一天（用于新鲜度比对）。 */
    public static LocalDate expectedLastDataDate(LocalDateTime now) {
        LocalDate today = now.toLocalDate();
        if (isTradingDay(today) && todayBarExpected(now)) {
            return today;
        }
        return lastTradingDay(today.minusDays(1));
    }

    /** 给出人看的「最近交易日」描述，例如「2026-11-11（周三）」。 */
    public static String describe(LocalDate date) {
        if (date == null) {
            return "—";
        }
        String[] names = {"周一", "周二", "周三", "周四", "周五", "周六", "周日"};
        return date + "（" + names[date.getDayOfWeek().getValue() - 1] + "）";
    }

    /** 指定年份的休市日（供接口/前端展示，只列工作日休市）。 */
    public static List<LocalDate> closedDaysOf(int year) {
        List<LocalDate> out = new ArrayList<>();
        for (LocalDate d : CLOSED_DAYS) {
            if (d.getYear() == year) {
                out.add(d);
            }
        }
        out.sort(LocalDate::compareTo);
        return out;
    }

    /** 距离下一交易日的自然日数（0 = 今天就是交易日）。 */
    public static long daysToNextTradingDay(LocalDateTime now) {
        LocalDate today = now.toLocalDate();
        if (isTradingDay(today)) {
            return 0;
        }
        return ChronoUnit.DAYS.between(today, nextTradingDay(today));
    }

    /** 调试用：当前状态一行摘要。 */
    public static String statusLine(LocalDateTime now) {
        return "交易日=" + isTradingDay(now.toLocalDate())
                + " 盘中=" + isTrading(now)
                + " 下一交易日=" + describe(nextTradingDay(now.toLocalDate()))
                + " 日历覆盖=" + covered(now.getYear());
    }
}
