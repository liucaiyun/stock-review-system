package com.yan.stockreview.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 归因统计。
 *
 * <p>这个类要防的是一个很隐蔽的错误：<b>归因分类与规则引擎的分支顺序不一致</b>。
 * 如果这里判错了，日报会给出「趋势门未过 18 只」，而实际上那 18 只里有一半是分歧日，
 * 用户会据此错误地以为「只要等趋势转好就能买」——比不给解释更糟。
 */
class SkipAttributionTest {

    @Test
    void bucketsAreSortedByCountDesc() {
        SkipAttribution a = new SkipAttribution();
        a.add(item("600001", SkipAttribution.Reason.TREND_GATE, 2));
        a.add(item("600002", SkipAttribution.Reason.TREND_GATE, 2));
        a.add(item("600003", SkipAttribution.Reason.TREND_GATE, 2));
        a.add(item("600004", SkipAttribution.Reason.DIVERGENCE, 3));

        List<Map<String, Object>> buckets = a.buckets();
        assertEquals(2, buckets.size());
        assertEquals("趋势门未过", buckets.get(0).get("label"));
        assertEquals(3, buckets.get(0).get("count"));
        assertEquals(75.0, buckets.get(0).get("pct"));
        assertEquals("分歧日被纪律拦下", buckets.get(1).get("label"));
        assertEquals(25.0, buckets.get(1).get("pct"));
    }

    @Test
    void oneLineShowsTopFourOnly() {
        SkipAttribution a = new SkipAttribution();
        for (int i = 0; i < 5; i++) {
            a.add(item("T" + i, SkipAttribution.Reason.TREND_GATE, 2));
        }
        for (int i = 0; i < 3; i++) {
            a.add(item("N" + i, SkipAttribution.Reason.NEAR_MISS, 1));
        }
        a.add(item("D0", SkipAttribution.Reason.DIVERGENCE, 2));
        a.add(item("H0", SkipAttribution.Reason.HELD, 0));

        String line = a.oneLine();
        assertTrue(line.startsWith("10 只中："), "应说明总评估数，实际：" + line);
        assertTrue(line.contains("趋势门未过 5"));
        assertTrue(line.contains("差一个零件共振 3"));
    }

    @Test
    void closestPutsHighestVotesFirst() {
        SkipAttribution a = new SkipAttribution();
        a.add(new SkipAttribution.Item("600001", "一票股", SkipAttribution.Reason.NEAR_MISS, 1, 0, "多1票", false));
        a.add(new SkipAttribution.Item("600002", "两票股", SkipAttribution.Reason.TREND_GATE, 2, 0, "2票但趋势门未过", false));
        a.add(new SkipAttribution.Item("600003", "三票股", SkipAttribution.Reason.DIVERGENCE, 3, 0, "3票但分歧", false));

        List<SkipAttribution.NearMiss> closest = a.closest(3);
        assertEquals(3, closest.size());
        assertEquals("600003", closest.get(0).code(), "共振票数最多的应排最前");
        assertEquals("600002", closest.get(1).code());
        assertEquals("600001", closest.get(2).code());
    }

    @Test
    void closestLimitsToRequestedCount() {
        SkipAttribution a = new SkipAttribution();
        for (int i = 0; i < 10; i++) {
            a.add(item("C" + i, SkipAttribution.Reason.NEAR_MISS, 1));
        }
        assertEquals(5, a.closest(5).size());
    }

    @Test
    void heldStocksAreNotTreatedAsNearMiss() {
        SkipAttribution a = new SkipAttribution();
        a.add(item("600001", SkipAttribution.Reason.HELD, 0));
        assertTrue(a.closest(5).isEmpty(), "已持仓不该出现在「最接近买点」里，那会误导加仓");
    }

    @Test
    void emptyAttributionDoesNotCrash() {
        SkipAttribution a = new SkipAttribution();
        assertTrue(a.isEmpty());
        assertEquals(0, a.total());
        assertEquals("本轮无候选被评估", a.oneLine());
        assertTrue(a.buckets().isEmpty());
        assertTrue(a.closest(5).isEmpty());
    }

    @Test
    void reasonLabelsAreChineseForEmail() {
        // 标签会直接出现在邮件里，必须是可读中文而不是枚举名
        for (SkipAttribution.Reason r : SkipAttribution.Reason.values()) {
            assertFalse(r.label().matches("[A-Z_]+"), r + " 的标签应为中文：" + r.label());
        }
    }

    private static SkipAttribution.Item item(String code, SkipAttribution.Reason reason, int votes) {
        return new SkipAttribution.Item(code, code, reason, votes, 0, "detail", votes >= 2);
    }
}
