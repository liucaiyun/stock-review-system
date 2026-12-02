package com.yan.stockreview.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * 积存金在 A 股规则工具里的特例。
 *
 * <p>积存金被复用了股票的撮合/持仓表，所以 {@link AShareRules} 必须认识它：
 * 否则「一手 100 股」会把 1 克当成不足一手直接拒掉，涨跌停判定也会把金价当股票算。
 */
class AShareRulesGoldTest {

    @Test
    void goldCodeIsRecognized() {
        assertTrue(AShareRules.isGold(AShareRules.GOLD_CODE));
        assertFalse(AShareRules.isGold("600519"));
        assertFalse(AShareRules.isGold(null));
    }

    @Test
    void gramsAreWholeNumbersNotLots() {
        assertEquals(12.0, AShareRules.roundToLot(12.9, AShareRules.GOLD_CODE), 1e-9);
        assertEquals(1.0, AShareRules.roundToLot(1.0, AShareRules.GOLD_CODE), 1e-9);
        assertEquals(0.0, AShareRules.roundToLot(0.9, AShareRules.GOLD_CODE), 1e-9);
        // 股票仍是整手
        assertEquals(100.0, AShareRules.roundToLot(199, "600519"), 1e-9);
    }

    @Test
    void goldHasNoPriceLimit() {
        assertEquals(0.0, AShareRules.limitPct(AShareRules.GOLD_CODE, false), 1e-9,
                "积存金没有涨跌停，返回 0 便于暴露误用");
    }

    @Test
    void affordableGramsKeepCashBuffer() {
        // 10 万 / 1.001 / 783.12 ≈ 127.6 → 127 克
        assertEquals(127, AShareRules.maxGoldGrams(100000, 783.12));
        assertEquals(0, AShareRules.maxGoldGrams(0, 783.12));
        assertEquals(0, AShareRules.maxGoldGrams(1000, 0));
    }
}
