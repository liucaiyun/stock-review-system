package com.yan.stockreview.strategy;

import com.yan.stockreview.util.Decimals;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * FIFO 持仓账本：用成交流水还原「还剩多少股 / 还剩多少成本 / 已实现盈亏」。
 * 已实现只计已卖出的那部分成本，未平仓买入不能算进已实现。
 *
 * <p>成本与盈亏用 {@link BigDecimal} 累加，避免 double 在多次买卖后出现分位漂移；
 * 对外输出的股数/金额仍按统一标度舍入为 double。
 */
public final class LotLedger {

    private static final int WORK_SCALE = 10;

    private LotLedger() {}

    public record Fill(String code, String direction, double shares, double price, Double amount) {}

    public record CodeState(String code, double remainingShares, double remainingCost, double realized) {
        public Double remainingCostPrice() {
            return remainingShares > 1e-6 ? remainingCost / remainingShares : null;
        }
    }

    /** 可变持仓批次：数量与剩余成本 */
    private static final class Lot {
        private BigDecimal shares;
        private BigDecimal cost;

        private Lot(BigDecimal shares, BigDecimal cost) {
            this.shares = shares;
            this.cost = cost;
        }
    }

    public static Map<String, CodeState> replay(List<Fill> fills) {
        Map<String, List<Lot>> lots = new LinkedHashMap<>();
        Map<String, BigDecimal> realized = new LinkedHashMap<>();
        if (fills == null) {
            return Map.of();
        }
        for (Fill f : fills) {
            if (f == null || f.code() == null || f.code().isBlank() || f.shares() <= 0 || f.price() <= 0) {
                continue;
            }
            String code = f.code().trim();
            String dir = f.direction() == null ? "" : f.direction().trim().toLowerCase();
            BigDecimal shares = BigDecimal.valueOf(f.shares());
            BigDecimal amt = f.amount() != null && f.amount() > 0
                    ? BigDecimal.valueOf(f.amount())
                    : shares.multiply(BigDecimal.valueOf(f.price()));
            lots.computeIfAbsent(code, k -> new ArrayList<>());
            realized.putIfAbsent(code, BigDecimal.ZERO);
            if ("buy".equals(dir)) {
                lots.get(code).add(new Lot(shares, amt));
            } else if ("sell".equals(dir)) {
                BigDecimal remain = shares;
                BigDecimal costTaken = BigDecimal.ZERO;
                List<Lot> queue = lots.get(code);
                while (remain.signum() > 0 && !queue.isEmpty()) {
                    Lot lot = queue.get(0);
                    BigDecimal take = lot.shares.min(remain);
                    BigDecimal lotCost = lot.shares.signum() <= 0
                            ? BigDecimal.ZERO
                            : lot.cost.multiply(take).divide(lot.shares, WORK_SCALE, RoundingMode.HALF_UP);
                    costTaken = costTaken.add(lotCost);
                    lot.shares = lot.shares.subtract(take);
                    lot.cost = lot.cost.subtract(lotCost);
                    remain = remain.subtract(take);
                    if (lot.shares.signum() <= 0) {
                        queue.remove(0);
                    }
                }
                // 卖超了（remain > 0）说明没有对应买入：多卖部分按 0 成本计，避免把账弄「好看」
                BigDecimal soldAmt = remain.signum() > 0
                        ? amt
                        : amt.multiply(shares.subtract(remain)).divide(shares, WORK_SCALE, RoundingMode.HALF_UP);
                realized.merge(code, soldAmt.subtract(costTaken), BigDecimal::add);
            }
        }
        Map<String, CodeState> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<Lot>> e : lots.entrySet()) {
            BigDecimal shares = BigDecimal.ZERO;
            BigDecimal cost = BigDecimal.ZERO;
            for (Lot lot : e.getValue()) {
                if (lot.shares.signum() > 0) {
                    shares = shares.add(lot.shares);
                    cost = cost.add(lot.cost);
                }
            }
            out.put(e.getKey(), new CodeState(e.getKey(),
                    Decimals.round(shares.doubleValue(), Decimals.SCALE_QTY),
                    Decimals.round(cost.doubleValue(), Decimals.SCALE_MONEY),
                    Decimals.round(realized.getOrDefault(e.getKey(), BigDecimal.ZERO).doubleValue(),
                            Decimals.SCALE_MONEY)));
        }
        for (Map.Entry<String, BigDecimal> e : realized.entrySet()) {
            out.putIfAbsent(e.getKey(), new CodeState(e.getKey(), 0, 0,
                    Decimals.round(e.getValue().doubleValue(), Decimals.SCALE_MONEY)));
        }
        return out;
    }
}
