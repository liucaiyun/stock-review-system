package com.yan.stockreview.sim;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 积存金单笔成交的费用口径。
 *
 * <p><b>和股票不一样：积存金没有佣金、印花税、过户费，成本就是银行报的买卖点差。</b>
 * 银行的「买入价」永远高于「赎回价」，按下确认键那一刻点差就被赚走了。所以这里不能照抄
 * {@link SimTradeCost}（否则会凭空多收一笔佣金），而要按「参考价 ± 点差/2」成交，
 * 把点差作为成交价的一部分。
 *
 * <p>参数口径（实测依据）：
 * <ul>
 *   <li>建行主动积存价 758.4 元、赎回价 752.4 元 → 一买一卖合计差 6 元，约金价的 0.79%；</li>
 *   <li>工行按「不高于积存金额 0.5%」收手续费，是另一种计费方式，但一买一卖的总成本同样接近 1%。</li>
 * </ul>
 * 所以默认用 <b>0.8%（买卖合计）</b> 的点差率，可以按自己开户行的实际牌价改配置。
 *
 * <p>{@code spreadCost} 只用于展示与统计「这笔交易被点差吃掉多少」，
 * <b>已经包含在成交价里，不再从现金里二次扣除</b>（扣两次会让模拟结果虚低）。
 */
public final class SimGoldCost {

    private SimGoldCost() {}

    /**
     * 算一笔积存金成交。
     *
     * @param quote     上海金参考价（元/克）
     * @param grams     克数（整数克）
     * @param sell      true=赎回（卖出）
     * @param spreadPct 买卖合计点差率（%），如 0.8 表示 0.8%
     */
    public static Breakdown compute(double quote, double grams, boolean sell, double spreadPct) {
        double halfPct = Math.max(0, spreadPct) / 200.0;
        double fillPrice = round2(sell ? quote * (1 - halfPct) : quote * (1 + halfPct));
        double amount = round2(fillPrice * grams);
        // 点差成本 = 与参考价的偏离 × 克数（买卖各承担一半点差）
        double spreadCost = round2(Math.abs(fillPrice - quote) * grams);
        double netCashFlow = sell ? amount : -amount;
        return new Breakdown(fillPrice, amount, spreadCost, netCashFlow);
    }

    private static double round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    public record Breakdown(
            double fillPrice,
            double amount,
            /** 点差成本（展示用，已含在成交价里） */
            double spreadCost,
            /** 现金净变动：买入为负，卖出为正 */
            double netCashFlow
    ) {}
}
