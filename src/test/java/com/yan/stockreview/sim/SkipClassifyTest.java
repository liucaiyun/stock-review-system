package com.yan.stockreview.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * 「为什么不买」归因的唯一真相源。
 *
 * <p>这套映射过去有个致命结构问题：{@code SimDecisionService} 里有一份
 * 与 {@link SimRuleEngine#evaluate} 分支顺序「必须保持一致」的副本。引擎改分支，
 * 副本静默漂移，日报照样输出「可信」的原因——错误的解释比没有解释更有害。
 *
 * <p>现在的结构：归因由引擎在分支判定处同源计算（{@code Verdict.skipReason}），
 * 决策服务只读取、不再映射。本测试直接守住引擎里的
 * {@link SimRuleEngine#skipReason}，它一旦被人改回「另起炉灶」的判断逻辑就会在这里暴露。
 */
class SkipClassifyTest {

    @Test
    void divergenceTakesPrecedenceOverTrendGate() {
        // 引擎分支顺序：分歧日 在 趋势门 之前判断（见 SimRuleEngine evaluate）
        assertEquals(SkipAttribution.Reason.DIVERGENCE, SimRuleEngine.skipReason(3, true, true),
                "同时满足分歧日和趋势门未过时，应归为分歧日（引擎里它先判断）");
    }

    @Test
    void trendGateWhenEnoughVotesButGateFailed() {
        assertEquals(SkipAttribution.Reason.TREND_GATE, SimRuleEngine.skipReason(2, false, false));
    }

    @Test
    void trendGatePassedButNotEnoughVotesIsNotTrendGate() {
        // 票数不够时，趋势门过了也不算「趋势门未过」——那是共振不足
        assertEquals(SkipAttribution.Reason.NEAR_MISS, SimRuleEngine.skipReason(1, true, false));
    }

    @Test
    void nearMissWhenOneVoteShort() {
        // MIN_RESONANCE = 2，少一票 = 1 票
        assertEquals(SkipAttribution.Reason.NEAR_MISS, SimRuleEngine.skipReason(1, false, false),
                "差一个零件共振是最有行动价值的信号，必须单独归类");
    }

    @Test
    void noResonanceWhenZeroVotes() {
        assertEquals(SkipAttribution.Reason.NO_RESONANCE, SimRuleEngine.skipReason(0, false, false));
    }

    @Test
    void zeroVotesWithSellSignalIsStillNoResonance() {
        // 有卖出信号但买入共振不足 —— 对「为什么不买」而言仍是共振不足
        assertEquals(SkipAttribution.Reason.NO_RESONANCE, SimRuleEngine.skipReason(0, false, false));
    }

    @Test
    void divergenceOnlyCountsWithEnoughVotes() {
        // 分歧日过滤只对「本可买入」的票有意义：1 票共振算不上机会，不算分歧日
        assertEquals(SkipAttribution.Reason.NEAR_MISS, SimRuleEngine.skipReason(1, false, true));
    }
}
