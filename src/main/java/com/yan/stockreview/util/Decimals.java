package com.yan.stockreview.util;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 金额/数量计算与统一的标度（scale）。
 *
 * <p>原先全项目用 {@code double} 做金额运算且各处四舍五入到不同位数（有的 2 位、有的 4 位、有的不舍入），
 * 累加时会看到 0.30000000000000004 这类漂移，且不同页面显示的「同一笔钱」可能差 1 分。
 * 这里把标度集中定义，金额运算走 {@link BigDecimal}，仅在边界转回 {@code double}，
 * 存储列与前端仍是数字，不改变接口。
 */
public final class Decimals {

    /** 金额（元） */
    public static final int SCALE_MONEY = 2;
    /** 价格 */
    public static final int SCALE_PRICE = 3;
    /** 股数 / 成本单价 */
    public static final int SCALE_QTY = 4;
    /** 百分比 */
    public static final int SCALE_PCT = 2;
    /** 比率（如净收益率） */
    public static final int SCALE_RATIO = 6;

    public static final RoundingMode MODE = RoundingMode.HALF_UP;

    private Decimals() {}

    public static BigDecimal of(double v) {
        return BigDecimal.valueOf(v);
    }

    public static BigDecimal of(Double v) {
        return v == null ? null : BigDecimal.valueOf(v);
    }

    public static BigDecimal mul(double a, double b) {
        return BigDecimal.valueOf(a).multiply(BigDecimal.valueOf(b));
    }

    /** 乘后按金额标度舍入为 double（用于 shares × price 之类）。 */
    public static double mulMoney(double a, double b) {
        return toDouble(BigDecimal.valueOf(a).multiply(BigDecimal.valueOf(b)), SCALE_MONEY);
    }

    /** 按标度舍入为 double。 */
    public static double toDouble(BigDecimal v, int scale) {
        return v == null ? 0 : v.setScale(scale, MODE).doubleValue();
    }

    /** 按标度舍入为可为 null 的 Double。 */
    public static Double toNullableDouble(BigDecimal v, int scale) {
        return v == null ? null : v.setScale(scale, MODE).doubleValue();
    }

    /** 按标度舍入为可为 null 的 Double（入参可为 null）。 */
    public static Double round(Double v, int scale) {
        return v == null ? null : BigDecimal.valueOf(v).setScale(scale, MODE).doubleValue();
    }

    public static double round(double v, int scale) {
        return BigDecimal.valueOf(v).setScale(scale, MODE).doubleValue();
    }

    /** 金额求和（先转 BigDecimal 再累加，最后统一舍入）。 */
    public static double sumMoney(Iterable<Double> values) {
        BigDecimal acc = BigDecimal.ZERO;
        if (values != null) {
            for (Double v : values) {
                if (v != null) {
                    acc = acc.add(BigDecimal.valueOf(v));
                }
            }
        }
        return toDouble(acc, SCALE_MONEY);
    }

    /** 安全除法（分母为 0 返回 null）。 */
    public static BigDecimal divide(BigDecimal numerator, BigDecimal denominator) {
        if (numerator == null || denominator == null || denominator.signum() == 0) {
            return null;
        }
        return numerator.divide(denominator, SCALE_RATIO + 4, MODE);
    }
}
