package com.yan.stockreview.sim;

import com.yan.stockreview.strategy.TradeCost;
import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 单笔订单的费用计算（逐项拆分）。
 *
 * <p>费率一律从 {@link TradeCost} 取，不在这里另写一份数字——
 * 否则前端「做T计算器」显示的盈亏和模拟盘对不上，用户会先怀疑代码、再怀疑数据，最后不信这套系统。
 *
 * <p>A 股三项费用，规则各不相同，分开算才对：
 * <ul>
 *   <li>佣金：万 2.5，<b>单笔最低 5 元</b>，买卖双向都收。小资金最痛的一项：买 5000 元也收 5 元，等于万 10。</li>
 *   <li>过户费：成交金额 0.001%，买卖双向。</li>
 *   <li>印花税：<b>只在卖出</b>收 0.05%。买入不收，所以买和卖的费用天生不对称。</li>
 * </ul>
 *
 * <p>滑点单列成 {@code slippageCost}，是「本可以按盘口价成交、实际折让掉的金额」，
 * 已经体现在成交价里，不再从现金里二次扣除——重复扣会让回测结果虚低。
 */
public final class SimTradeCost {

    private static final int SCALE = 2;
    private static final RoundingMode MODE = RoundingMode.HALF_UP;

    private SimTradeCost() {}

    /** 买入成交价（含滑点，买贵一点） */
    public static double buyFillPrice(double quote) {
        return round(quote * (1 + TradeCost.SLIPPAGE), 3);
    }

    /** 卖出成交价（含滑点，卖便宜一点） */
    public static double sellFillPrice(double quote) {
        return round(quote * (1 - TradeCost.SLIPPAGE), 3);
    }

    /** 佣金：万 2.5，不足 5 元按 5 元 */
    public static double commission(double amount) {
        BigDecimal raw = BigDecimal.valueOf(amount).multiply(BigDecimal.valueOf(TradeCost.COMMISSION_RATE));
        BigDecimal min = BigDecimal.valueOf(TradeCost.COMMISSION_MIN);
        return round(raw.max(min).doubleValue(), SCALE);
    }

    /** 过户费：双向 0.001% */
    public static double transferFee(double amount) {
        return round(amount * TradeCost.TRANSFER_FEE, SCALE);
    }

    /** 印花税：仅卖出 0.05% */
    public static double stampTax(double amount, boolean sell) {
        return sell ? round(amount * TradeCost.STAMP_TAX, SCALE) : 0.0;
    }

    /**
     * 完整算一笔。
     *
     * @param quote   决策时看到的报价
     * @param shares  股数（100 的整数倍）
     * @param sell    true=卖出
     */
    public static Breakdown compute(double quote, double shares, boolean sell) {
        double fillPrice = sell ? sellFillPrice(quote) : buyFillPrice(quote);
        double amount = round(fillPrice * shares, SCALE);
        double commission = commission(amount);
        double transfer = transferFee(amount);
        double stamp = stampTax(amount, sell);
        double totalFee = round(commission + transfer + stamp, SCALE);
        // 滑点成本：按盘口价能成交的金额 与 实际成交金额 的差
        double slippage = round(Math.abs(quote - fillPrice) * shares, SCALE);
        double netCash = sell
                ? round(amount - totalFee, SCALE)
                : round(-(amount + totalFee), SCALE);
        return new Breakdown(fillPrice, amount, commission, stamp, transfer, slippage, totalFee, netCash);
    }

    private static double round(double v, int scale) {
        return BigDecimal.valueOf(v).setScale(scale, MODE).doubleValue();
    }

    public record Breakdown(
            double fillPrice,
            double amount,
            double commission,
            double stampTax,
            double transferFee,
            double slippageCost,
            double totalFee,
            double netCashFlow
    ) {}
}
