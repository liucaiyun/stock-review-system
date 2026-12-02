package com.yan.stockreview.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class TradingCalendarTest {

    @Test
    void weekendsAreNotTradingDays() {
        // 2026-11-07 周六、2026-11-08 周日
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 11, 7)));
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 11, 8)));
        // 2026-11-09 周一
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2026, 11, 9)));
    }

    @Test
    void holidaysAreNotTradingDays() {
        // 2026 国庆：10/1(周四) ~ 10/7(周三)，10/8 周四开市
        for (int d = 1; d <= 7; d++) {
            assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 10, d)),
                    "2026-10-" + d + " 应休市");
        }
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2026, 10, 8)));

        // 2026 春节：2/15(周日) ~ 2/23(周一)，2/24 周二开市
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 2, 16)));
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 2, 23)));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2026, 2, 24)));

        // 2025 春节：1/28 ~ 2/4，2/5 开市
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2025, 1, 28)));
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2025, 2, 4)));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2025, 2, 5)));
    }

    @Test
    void countTradingDaysAfterSkipsHolidays() {
        // 节前最后交易日 2026-09-30 → 节后首日 2026-10-08，中间 0 个交易日（10/1~10/7 全休）
        assertEquals(0, TradingCalendar.countTradingDaysAfter(
                LocalDate.of(2026, 9, 30), LocalDate.of(2026, 10, 7)));
        // 到 10/8 当天算 1 个
        assertEquals(1, TradingCalendar.countTradingDaysAfter(
                LocalDate.of(2026, 9, 30), LocalDate.of(2026, 10, 8)));
    }

    @Test
    void nextAndLastTradingDay() {
        // 2026-09-30 之后是 10-08（国庆）
        assertEquals(LocalDate.of(2026, 10, 8),
                TradingCalendar.nextTradingDay(LocalDate.of(2026, 9, 30)));
        // 2026-10-03（假期中）往前看是 09-30
        assertEquals(LocalDate.of(2026, 9, 30),
                TradingCalendar.lastTradingDay(LocalDate.of(2026, 10, 3)));
        // 周五的下一个交易日是周一
        assertEquals(LocalDate.of(2026, 11, 9),
                TradingCalendar.nextTradingDay(LocalDate.of(2026, 11, 6)));
    }

    @Test
    void isTradingRespectsSessionsAndHolidays() {
        LocalDate day = LocalDate.of(2026, 11, 9); // 周一
        assertFalse(TradingCalendar.isTrading(LocalDateTime.of(day, java.time.LocalTime.of(9, 0))));
        assertTrue(TradingCalendar.isTrading(LocalDateTime.of(day, java.time.LocalTime.of(10, 0))));
        assertFalse(TradingCalendar.isTrading(LocalDateTime.of(day, java.time.LocalTime.of(12, 0))));
        assertTrue(TradingCalendar.isTrading(LocalDateTime.of(day, java.time.LocalTime.of(14, 0))));
        assertFalse(TradingCalendar.isTrading(LocalDateTime.of(day, java.time.LocalTime.of(15, 30))));

        // 假期中的交易时段也不算盘中
        assertFalse(TradingCalendar.isTrading(
                LocalDateTime.of(LocalDate.of(2026, 10, 2), java.time.LocalTime.of(10, 0))));
    }

    @Test
    void expectedLastDataDateHandlesPendingBar() {
        // 交易日开盘前：今天这根还没有，预期数据到上一个交易日
        LocalDateTime beforeOpen = LocalDateTime.of(2026, 11, 11, 9, 0);
        assertEquals(LocalDate.of(2026, 11, 10),
                TradingCalendar.expectedLastDataDate(beforeOpen));

        // 交易日收盘后：预期包含今天
        LocalDateTime afterClose = LocalDateTime.of(2026, 11, 11, 16, 0);
        assertEquals(LocalDate.of(2026, 11, 11),
                TradingCalendar.expectedLastDataDate(afterClose));

        // 假期中：预期是节前最后一个交易日
        LocalDateTime holiday = LocalDateTime.of(2026, 10, 3, 20, 0);
        assertEquals(LocalDate.of(2026, 9, 30),
                TradingCalendar.expectedLastDataDate(holiday));
    }

    @Test
    void coverageFallsBackOutsideTable() {
        assertTrue(TradingCalendar.covered(2025));
        assertTrue(TradingCalendar.covered(2026));
        // 表外年份只按工作日判断，不能崩
        assertFalse(TradingCalendar.covered(2030));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2030, 3, 5))); // 周二
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2030, 3, 9))); // 周六
    }

    @Test
    void closedDaysOfYearIsSorted() {
        var days = TradingCalendar.closedDaysOf(2026);
        assertFalse(days.isEmpty());
        for (int i = 1; i < days.size(); i++) {
            assertTrue(days.get(i - 1).isBefore(days.get(i)));
        }
        // 只应有工作日休市（周末不重复登记）
        for (LocalDate d : days) {
            assertTrue(d.getDayOfWeek().getValue() <= 5, d + " 是周末，不该出现在休市表");
        }
    }

    @Test
    void klineTtlBoundsStalenessWithinOneDecisionRound() {
        // 盘中的最后一根 K 线是生长中的 bar：缓存必须在一轮决策（30 分钟）内过期，
        // 否则决策用的价格和实时报价会有数小时的时点错配。
        // 收盘后日 K 不再变化，应长缓存，避免每轮重复拉取。
        java.time.Duration ttl = TradingCalendar.klineTtl();
        if (TradingCalendar.isTradingNow()) {
            assertTrue(ttl.toMinutes() <= 30, "盘中 K 线 TTL=" + ttl + "，staleness 不得超过一轮决策");
        } else {
            assertTrue(ttl.toHours() >= 1, "盘后日K不变，TTL=" + ttl + "，应至少 1 小时");
        }
    }
}
