package com.yan.stockreview.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * 积存金费用口径的护栏。
 *
 * <p>这套算法只有一件事不能错：<b>点差必须已经体现在成交价里，不能再从现金里扣一次</b>。
 * 一旦这里写成「成交价照参考价算 + 再收一笔点差」，账户会凭空少钱，
 * 而且看起来像「金价没动却一直亏」，很难从页面上看出是费用算错了。
 */
class SimGoldCostTest {

    private static final double SPREAD = 0.8;

    @Test
    void buyPaysHalfSpreadAboveReference() {
        // 780 × (1 + 0.4%) = 783.12
        SimGoldCost.Breakdown b = SimGoldCost.compute(780, 10, false, SPREAD);
        assertEquals(783.12, b.fillPrice(), 1e-9);
        assertEquals(7831.20, b.amount(), 1e-9);
        assertEquals(31.20, b.spreadCost(), 1e-9);
        assertEquals(-7831.20, b.netCashFlow(), 1e-9, "买入现金只能是成交额，不能再扣一次点差");
    }

    @Test
    void sellReceivesHalfSpreadBelowReference() {
        SimGoldCost.Breakdown b = SimGoldCost.compute(780, 10, true, SPREAD);
        assertEquals(776.88, b.fillPrice(), 1e-9);
        assertEquals(7768.80, b.amount(), 1e-9);
        assertEquals(31.20, b.spreadCost(), 1e-9);
        assertEquals(7768.80, b.netCashFlow(), 1e-9);
    }

    @Test
    void roundTripCostsExactlyTwoHalfSpreads() {
        SimGoldCost.Breakdown buy = SimGoldCost.compute(780, 10, false, SPREAD);
        SimGoldCost.Breakdown sell = SimGoldCost.compute(780, 10, true, SPREAD);
        // 一进一出、金价不动，损失 = 两个半段点差 = 6 元/克 × 10 克
        assertEquals(-62.40, sell.netCashFlow() + buy.netCashFlow(), 1e-9);
        assertEquals(62.40, buy.spreadCost() + sell.spreadCost(), 1e-9);
    }

    @Test
    void zeroSpreadMeansReferencePrice() {
        SimGoldCost.Breakdown b = SimGoldCost.compute(800, 2, false, 0);
        assertEquals(800.00, b.fillPrice(), 1e-9);
        assertEquals(0.0, b.spreadCost(), 1e-9);
        assertEquals(-1600.00, b.netCashFlow(), 1e-9);
    }

    @Test
    void priceAndAmountAreRoundedToCents() {
        // 783.45 × 1.004 = 786.5838 → 786.58；3 克 → 2359.74；偏离 3.13 × 3 = 9.39
        SimGoldCost.Breakdown b = SimGoldCost.compute(783.45, 3, false, SPREAD);
        assertEquals(786.58, b.fillPrice(), 1e-9);
        assertEquals(2359.74, b.amount(), 1e-9);
        assertEquals(9.39, b.spreadCost(), 1e-9);
        assertTrue(b.netCashFlow() < 0);
    }
}
