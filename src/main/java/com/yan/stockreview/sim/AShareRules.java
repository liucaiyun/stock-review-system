package com.yan.stockreview.sim;

/**
 * A 股交易规则（模拟盘撮合要用到的硬约束）。
 *
 * <p>这些规则不是「细节」，是<b>决定回测是否可信</b>的地方。少了它们，模拟盘会给出做不到的结果：
 * 今天买的明天才能卖（T+1）、涨停买不进去、跌停卖不掉、只能按 100 股整数倍下单。
 *
 * <p>涨跌停幅度按板块区分：
 * <ul>
 *   <li>主板（沪深 60/00 开头）：±10%</li>
 *   <li>创业板（300 开头）、科创板（688 开头）：±20%</li>
 *   <li>北交所（8/4/92 开头）：±30%</li>
 *   <li>ST / *ST：主板 ±5%（创业板/科创板 ST 为 ±20%）</li>
 *   <li>新股上市首日无涨跌幅限制——模拟盘不参与上市 60 日内新股，直接跳过</li>
 * </ul>
 */
public final class AShareRules {

    /** 一手 = 100 股，买入必须是整数倍 */
    public static final int LOT_SIZE = 100;

    /** ETF / LOF 也按 100 份一手 */
    public static final int ETF_LOT_SIZE = 100;

    /** 积存金的统一代码（模拟盘内部标识，不是股票代码） */
    public static final String GOLD_CODE = "GOLD";

    /** 积存金的行情标识：非 A 股 secid，行情走 GoldQuoteClient */
    public static final String GOLD_SECID = "GOLD.AUTD";

    /** 积存金最小交易单位：1 克 */
    public static final double GOLD_MIN_GRAM = 1.0;

    private AShareRules() {}

    /** 是否积存金（模拟盘内部代码 GOLD） */
    public static boolean isGold(String code) {
        return GOLD_CODE.equals(code);
    }

    /** 是否 ETF/LOF（代码段判定，与复盘系统的 assetType 口径保持一致） */
    public static boolean isFund(String code) {
        if (code == null || code.length() < 6) {
            return false;
        }
        return code.startsWith("51") || code.startsWith("15") || code.startsWith("16")
                || code.startsWith("18") || code.startsWith("56") || code.startsWith("58");
    }

    /** 是否科创板 */
    public static boolean isStar(String code) {
        return code != null && code.startsWith("688");
    }

    /** 是否创业板 */
    public static boolean isChiNext(String code) {
        return code != null && code.startsWith("300") || (code != null && code.startsWith("301"));
    }

    /** 是否北交所 */
    public static boolean isBeijing(String code) {
        if (code == null || code.length() < 6) {
            return false;
        }
        return code.startsWith("8") || code.startsWith("4") || code.startsWith("92");
    }

    /** 是否主板 */
    public static boolean isMainBoard(String code) {
        return !isStar(code) && !isChiNext(code) && !isBeijing(code) && !isFund(code);
    }

    /**
     * 涨跌停幅度（小数，如 0.10 表示 10%）。
     *
     * @param st 是否 ST/*ST（名称含 ST 即按 ST 处理）
     */
    public static double limitPct(String code, boolean st) {
        if (isGold(code)) {
            // 积存金没有涨跌停，该值不应被用到；给 0 便于在排查时暴露误用
            return 0;
        }
        if (isFund(code)) {
            // ETF 涨跌幅限制 10%
            return 0.10;
        }
        if (isBeijing(code)) {
            return 0.30;
        }
        if (isStar(code) || isChiNext(code)) {
            // 创业板/科创板 ST 仍是 20%
            return 0.20;
        }
        return st ? 0.05 : 0.10;
    }

    /** 名称里是否带 ST 标记 */
    public static boolean isSt(String name) {
        if (name == null) {
            return false;
        }
        String upper = name.toUpperCase();
        return upper.contains("ST");
    }

    /**
     * 涨停价（A 股按四舍五入到分）。
     */
    public static double limitUpPrice(double prevClose, String code, boolean st) {
        double pct = limitPct(code, st);
        return Math.round(prevClose * (1 + pct) * 100.0) / 100.0;
    }

    /** 跌停价 */
    public static double limitDownPrice(double prevClose, String code, boolean st) {
        double pct = limitPct(code, st);
        return Math.round(prevClose * (1 - pct) * 100.0) / 100.0;
    }

    /** 按可用资金算出最多能买几手（含费用），向下取整到手 */
    public static int maxLots(double cash, double price) {
        if (!(price > 0) || !(cash > 0)) {
            return 0;
        }
        // 预留 0.5% 给费用与滑点，避免算出「刚好差几块钱」的订单
        double budget = cash / 1.005;
        int shares = (int) Math.floor(budget / price / LOT_SIZE) * LOT_SIZE;
        return Math.max(shares, 0);
    }

    /** 把股数向下取整到整手；积存金按克，取整克即可 */
    public static double roundToLot(double shares, String code) {
        if (isGold(code)) {
            return Math.max(0, Math.floor(shares));
        }
        int lot = isFund(code) ? ETF_LOT_SIZE : LOT_SIZE;
        return Math.floor(shares / lot) * lot;
    }

    /**
     * 积存金能买的最大克数（按现金与含点差的买入价估算，留 0.1% 余量防「差几块钱」）。
     */
    public static int maxGoldGrams(double cash, double buyPrice) {
        if (!(buyPrice > 0) || !(cash > 0)) {
            return 0;
        }
        double budget = cash / 1.001;
        return Math.max((int) Math.floor(budget / buyPrice), 0);
    }
}
