package com.yan.stockreview.strategy;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yan.stockreview.dto.KlineBar;
import com.yan.stockreview.dto.SimTrade;
import com.yan.stockreview.dto.TradeStats;
import java.util.List;
import org.junit.jupiter.api.Test;

class StrategyEngineTest {

    @Test
    void unconditionalBaselineTradesAndLosesOnFlatMarket() {
        List<KlineBar> bars = TradeSimulatorTest.flat(80, 100, 1.0);
        List<SimTrade> trades = new StrategyEngine().unconditionalBaseline(bars, null);
        assertFalse(trades.isEmpty(), "无条件基线应当能建出交易");
        // 平盘行情、只扣成本：期望值必须为负（天下没有免费午餐）
        TradeStats ts = TradeStats.from(trades, 1);
        assertTrue(ts.expectancyR() < 0, "平盘期望值应为负，实际=" + ts.expectancyR());
    }
}
