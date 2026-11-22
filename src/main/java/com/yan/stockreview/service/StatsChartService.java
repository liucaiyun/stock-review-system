package com.yan.stockreview.service;

import com.yan.stockreview.entity.DailyReview;
import com.yan.stockreview.entity.TradeRecord;
import com.yan.stockreview.strategy.LotLedger;
import com.yan.stockreview.util.Decimals;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Service;

@Service
public class StatsChartService {

    private final TradeService tradeService;
    private final ReviewService reviewService;
    private final WatchlistService watchlistService;
    private final DisciplineService disciplineService;

    public StatsChartService(TradeService tradeService, ReviewService reviewService,
                             WatchlistService watchlistService, DisciplineService disciplineService) {
        this.tradeService = tradeService;
        this.reviewService = reviewService;
        this.watchlistService = watchlistService;
        this.disciplineService = disciplineService;
    }

    public Map<String, Object> charts() {
        List<TradeRecord> trades = tradeService.list();
        Map<String, BigDecimal> monthlyBuy = new TreeMap<>();
        Map<String, BigDecimal> monthlySell = new TreeMap<>();
        Map<String, Integer> dirCount = new LinkedHashMap<>();
        dirCount.put("buy", 0);
        dirCount.put("sell", 0);
        BigDecimal buyAmt = BigDecimal.ZERO;
        BigDecimal sellAmt = BigDecimal.ZERO;
        for (TradeRecord t : trades) {
            if (t.getTradeDate() == null) {
                continue;
            }
            String month = t.getTradeDate().withDayOfMonth(1).toString().substring(0, 7);
            BigDecimal amt = t.getAmount() == null ? BigDecimal.ZERO : BigDecimal.valueOf(t.getAmount());
            if ("buy".equals(t.getDirection())) {
                monthlyBuy.merge(month, amt, BigDecimal::add);
                buyAmt = buyAmt.add(amt);
                dirCount.merge("buy", 1, Integer::sum);
            } else {
                monthlySell.merge(month, amt, BigDecimal::add);
                sellAmt = sellAmt.add(amt);
                dirCount.merge("sell", 1, Integer::sum);
            }
        }
        Map<String, List<TradeRecord>> byCode = new LinkedHashMap<>();
        List<TradeRecord> chrono = new ArrayList<>();
        for (TradeRecord t : trades) {
            if (t.getTradeDate() != null) {
                chrono.add(t);
            }
        }
        chrono.sort((a, b) -> {
            int c = a.getTradeDate().compareTo(b.getTradeDate());
            if (c != 0) {
                return c;
            }
            long ida = a.getId() == null ? 0L : a.getId();
            long idb = b.getId() == null ? 0L : b.getId();
            return Long.compare(ida, idb);
        });
        for (TradeRecord t : chrono) {
            byCode.computeIfAbsent(t.getCode(), k -> new ArrayList<>()).add(t);
        }
        List<LotLedger.Fill> fills = new ArrayList<>();
        for (TradeRecord t : chrono) {
            if (t.getShares() == null || t.getShares() <= 0 || t.getPrice() == null || t.getPrice() <= 0) {
                continue;
            }
            fills.add(new LotLedger.Fill(t.getCode(), t.getDirection(), t.getShares(), t.getPrice(), t.getAmount()));
        }
        Map<String, LotLedger.CodeState> ledger = LotLedger.replay(fills);
        List<Map<String, Object>> stockStats = new ArrayList<>();
        for (Map.Entry<String, List<TradeRecord>> e : byCode.entrySet()) {
            BigDecimal cost = BigDecimal.ZERO;
            BigDecimal income = BigDecimal.ZERO;
            String name = e.getValue().get(0).getName();
            for (TradeRecord t : e.getValue()) {
                BigDecimal amt = t.getAmount() == null ? BigDecimal.ZERO : BigDecimal.valueOf(t.getAmount());
                if ("buy".equals(t.getDirection())) cost = cost.add(amt);
                else income = income.add(amt);
            }
            LotLedger.CodeState st = ledger.get(e.getKey());
            double realized = st == null ? 0 : st.realized();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("code", e.getKey());
            row.put("name", name);
            row.put("buyAmount", Decimals.toDouble(cost, Decimals.SCALE_MONEY));
            row.put("sellAmount", Decimals.toDouble(income, Decimals.SCALE_MONEY));
            row.put("realized", round(realized));
            row.put("remainingShares", st == null ? 0 : st.remainingShares());
            row.put("remainingCost", st == null ? 0 : st.remainingCost());
            row.put("trades", e.getValue().size());
            stockStats.add(row);
        }
        stockStats.sort((a, b) -> Double.compare((Double) b.get("realized"), (Double) a.get("realized")));

        List<DailyReview> reviews = reviewService.recent();
        Collections.reverse(reviews);
        List<String> reviewDates = new ArrayList<>();
        List<Integer> sentiments = new ArrayList<>();
        Map<String, Integer> mistakeCount = new LinkedHashMap<>();
        for (DailyReview r : reviews) {
            if (r.getReviewDate() == null) {
                continue;
            }
            reviewDates.add(r.getReviewDate().toString());
            sentiments.add(r.getSentiment() == null ? 3 : r.getSentiment());
            if (r.getMistakeTags() != null && !r.getMistakeTags().isBlank()) {
                for (String tag : r.getMistakeTags().split(",")) {
                    String t = tag.trim();
                    if (!t.isEmpty()) {
                        mistakeCount.merge(t, 1, Integer::sum);
                    }
                }
            }
        }
        List<Map<String, Object>> mistakes = new ArrayList<>();
        mistakeCount.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .forEach(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("tag", e.getKey());
                    m.put("count", e.getValue());
                    mistakes.add(m);
                });

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("tradeCount", trades.size());
        map.put("buyAmount", Decimals.toDouble(buyAmt, Decimals.SCALE_MONEY));
        map.put("sellAmount", Decimals.toDouble(sellAmt, Decimals.SCALE_MONEY));
        map.put("dirCount", dirCount);
        map.put("months", mergeMonths(monthlyBuy, monthlySell));
        map.put("stockStats", stockStats.size() > 12 ? new ArrayList<>(stockStats.subList(0, 12)) : stockStats);
        map.put("reviewDates", reviewDates);
        map.put("sentiments", sentiments);
        map.put("mistakes", mistakes);
        try {
            map.put("discipline", disciplineService.summary());
        } catch (Exception ignored) {
        }
        var positions = watchlistService.positionOverviewLocal();
        map.put("positionCount", positions.getCount());
        map.put("positionCost", positions.getTotalCost());
        map.put("positionMarket", positions.getTotalMarket());
        map.put("positionPl", positions.getTotalPl());
        map.put("positionPlPct", positions.getTotalPlPct());
        map.put("positions", positions.getItems());
        map.put("from", chrono.isEmpty() ? null : chrono.get(0).getTradeDate());
        map.put("to", LocalDate.now());
        return map;
    }

    private List<Map<String, Object>> mergeMonths(Map<String, BigDecimal> buy, Map<String, BigDecimal> sell) {
        TreeMap<String, Void> months = new TreeMap<>();
        buy.keySet().forEach(m -> months.put(m, null));
        sell.keySet().forEach(m -> months.put(m, null));
        List<Map<String, Object>> list = new ArrayList<>();
        for (String m : months.keySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("month", m);
            row.put("buy", Decimals.toDouble(buy.getOrDefault(m, BigDecimal.ZERO), Decimals.SCALE_MONEY));
            row.put("sell", Decimals.toDouble(sell.getOrDefault(m, BigDecimal.ZERO), Decimals.SCALE_MONEY));
            list.add(row);
        }
        return list;
    }

    private static double round(double v) {
        return Decimals.round(v, Decimals.SCALE_MONEY);
    }
}
