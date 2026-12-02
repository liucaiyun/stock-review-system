package com.yan.stockreview.controller;

import com.yan.stockreview.entity.SimOrder;
import com.yan.stockreview.entity.SimReport;
import com.yan.stockreview.repository.SimReportRepository;
import com.yan.stockreview.sim.SimAuthService;
import com.yan.stockreview.sim.SimGoldReportService;
import com.yan.stockreview.sim.SimGoldService;
import com.yan.stockreview.sim.SimGoldTradingService;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 积存金模拟盘接口（独立账户）。
 *
 * <p>登录复用模拟盘的 {@code X-Sim-Token}：同一套登录，操作的是另一个独立账户
 * （{@link com.yan.stockreview.entity.SimAccount#KIND_GOLD}）。
 * 这样两边的资金、持仓、成交天然隔离，又不用再记一个密码。
 */
@RestController
@RequestMapping("/api/sim/gold")
public class SimGoldController {

    private final SimAuthService authService;
    private final SimGoldService goldService;
    private final SimGoldTradingService tradingService;
    private final SimGoldReportService reportService;
    private final SimReportRepository reportRepo;

    public SimGoldController(SimAuthService authService,
                             SimGoldService goldService,
                             SimGoldTradingService tradingService,
                             SimGoldReportService reportService,
                             SimReportRepository reportRepo) {
        this.authService = authService;
        this.goldService = goldService;
        this.tradingService = tradingService;
        this.reportService = reportService;
        this.reportRepo = reportRepo;
    }

    // ---------- 概览 ----------

    @GetMapping("/overview")
    public ResponseEntity<Map<String, Object>> overview(
            @RequestHeader(value = "X-Sim-Token", required = false) String token) {
        if (authService.verify(token) == null) {
            return unauthorized();
        }
        if (!goldService.enabled()) {
            return ResponseEntity.badRequest().body(Map.of("message", "积存金模拟盘未启用（sim.gold.enabled=false）"));
        }
        return ResponseEntity.ok(goldService.overview());
    }

    /** 手工买入 / 赎回（单位：克） */
    @PostMapping("/order")
    public ResponseEntity<Map<String, Object>> order(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @RequestBody Map<String, Object> body) {
        if (authService.verify(token) == null) {
            return unauthorized();
        }
        try {
            String direction = String.valueOf(body.get("direction")).toUpperCase();
            double grams = Double.parseDouble(String.valueOf(body.get("grams")));
            Long accountId = goldService.accountId();
            String note = body.get("note") == null ? "" : String.valueOf(body.get("note")).trim();
            if (note.isEmpty()) {
                note = "手工下单";
            }
            SimGoldTradingService.Fill fill;
            if ("BUY".equals(direction)) {
                fill = tradingService.buy(accountId, grams, "MANUAL", note);
            } else if ("SELL".equals(direction)) {
                fill = tradingService.sell(accountId, grams, "MANUAL", note);
            } else {
                return ResponseEntity.badRequest().body(Map.of("message", "方向只能是 BUY 或 SELL"));
            }
            if (!fill.ok()) {
                return ResponseEntity.badRequest().body(Map.of("message", fill.rejectReason()));
            }
            SimOrder o = fill.order();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", true);
            m.put("orderId", o.getId());
            m.put("fillPrice", o.getFillPrice());
            m.put("grams", o.getShares());
            m.put("amount", o.getAmount());
            m.put("spreadCost", o.getTotalFee());
            m.put("realizedPnl", o.getRealizedPnl());
            m.put("message", String.format("%s %s 克 @%.2f 元/克，成交额 %.2f 元，点差成本 %.2f 元",
                    "BUY".equals(direction) ? "买入" : "赎回", fmt(o.getShares()), nz(o.getFillPrice()),
                    nz(o.getAmount()), nz(o.getTotalFee())));
            return ResponseEntity.ok(m);
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    // ---------- 成交记录 ----------

    @GetMapping("/orders")
    public ResponseEntity<Map<String, Object>> orders(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @RequestParam(required = false) String date,
            @RequestParam(defaultValue = "100") int limit) {
        if (authService.verify(token) == null) {
            return unauthorized();
        }
        LocalDate d = date == null || date.isBlank() ? null : LocalDate.parse(date);
        List<SimOrder> list = goldService.orders(d, limit);
        List<Map<String, Object>> rows = goldService.orderRows(list);
        double feeSum = 0;
        for (Map<String, Object> row : rows) {
            feeSum += row.get("spreadCost") == null ? 0 : ((Number) row.get("spreadCost")).doubleValue();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("size", rows.size());
        out.put("spreadSum", Math.round(feeSum * 100.0) / 100.0);
        out.put("items", rows);
        return ResponseEntity.ok(out);
    }

    // ---------- 报告 ----------

    @GetMapping("/reports")
    public ResponseEntity<Map<String, Object>> reports(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @RequestParam(defaultValue = "30") int limit) {
        if (authService.verify(token) == null) {
            return unauthorized();
        }
        List<SimReport> list = reportRepo.findByAccountIdOrderByReportDateDesc(
                goldService.accountId(), PageRequest.of(0, Math.min(Math.max(limit, 1), 200)));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (SimReport r : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("reportDate", r.getReportDate());
            m.put("totalAsset", r.getTotalAsset());
            m.put("dayPnl", r.getDayPnl());
            m.put("dayPnlPct", r.getDayPnlPct());
            m.put("totalReturnPct", r.getTotalReturnPct());
            m.put("buyCount", r.getBuyCount());
            m.put("sellCount", r.getSellCount());
            m.put("totalFee", r.getTotalFee());
            m.put("realizedPnl", r.getRealizedPnl());
            m.put("positionCount", r.getPositionCount());
            m.put("benchmarkPct", r.getBenchmarkPct());
            m.put("excessPct", r.getExcessPct());
            m.put("marketNote", r.getMarketNote());
            rows.add(m);
        }
        return ResponseEntity.ok(Map.of("size", rows.size(), "items", rows));
    }

    @GetMapping("/report/{date}")
    public ResponseEntity<Map<String, Object>> report(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @PathVariable String date) {
        if (authService.verify(token) == null) {
            return unauthorized();
        }
        LocalDate d = LocalDate.parse(date);
        SimReport r = reportRepo.findByAccountIdAndReportDate(goldService.accountId(), d).orElse(null);
        if (r == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", d + " 还没有积存金报告，可点击「生成今日报告」"));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reportDate", r.getReportDate());
        m.put("totalAsset", r.getTotalAsset());
        m.put("cash", r.getCash());
        m.put("positionValue", r.getPositionValue());
        m.put("dayPnl", r.getDayPnl());
        m.put("dayPnlPct", r.getDayPnlPct());
        m.put("totalReturnPct", r.getTotalReturnPct());
        m.put("buyCount", r.getBuyCount());
        m.put("sellCount", r.getSellCount());
        m.put("totalFee", r.getTotalFee());
        m.put("realizedPnl", r.getRealizedPnl());
        m.put("positionCount", r.getPositionCount());
        m.put("benchmarkPct", r.getBenchmarkPct());
        m.put("excessPct", r.getExcessPct());
        m.put("marketNote", r.getMarketNote());
        m.put("summary", r.getSummary());
        m.put("outlook", r.getOutlook());
        return ResponseEntity.ok(m);
    }

    @PostMapping("/report/generate")
    public ResponseEntity<Map<String, Object>> generateReport(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @RequestBody(required = false) Map<String, Object> body) {
        if (authService.verify(token) == null) {
            return unauthorized();
        }
        try {
            LocalDate d = LocalDate.now();
            if (body != null && body.get("date") != null) {
                d = LocalDate.parse(String.valueOf(body.get("date")));
            }
            SimReport r = reportService.generate(goldService.accountId(), d);
            return ResponseEntity.ok(Map.of("ok", true, "reportDate", r.getReportDate(),
                    "message", d + " 积存金报告已生成"));
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    // ---------- 规则 / 重置 ----------

    @GetMapping("/rules")
    public Map<String, Object> rules() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("minGram", goldService.minGram());
        m.put("spreadPct", goldService.spreadPct());
        m.put("session", goldService.sessionText());
        m.put("sessionCheck", goldService.sessionCheck());
        m.put("settlement", "T+0：当日买入当日可赎回（与股票 T+1 不同）");
        m.put("fee", "只有银行点差，没有佣金/印花税/过户费；点差已含在成交价里");
        m.put("initialCapital", "独立账户 10 万，与股票模拟盘互不挪用");
        m.put("quote", "上海金 Au(T+D) 参考价（新浪 gds_AUTD），5 分钟缓存");
        return m;
    }

    /** 重置积存金账户（只清积存金的持仓/成交/报告，不碰股票模拟盘） */
    @PostMapping("/reset")
    public ResponseEntity<Map<String, Object>> reset(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @RequestBody(required = false) Map<String, Object> body) {
        if (authService.verify(token) == null) {
            return unauthorized();
        }
        if (body == null || !"RESET".equals(String.valueOf(body.get("confirm")))) {
            return ResponseEntity.badRequest().body(Map.of("message",
                    "需要确认：请求体带 {\"confirm\":\"RESET\"}"));
        }
        try {
            double capital = goldService.reset();
            return ResponseEntity.ok(Map.of("ok", true,
                    "message", "积存金模拟盘已重置，资金恢复 " + capital + " 元（股票模拟盘不受影响）"));
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    // ---------- 工具 ----------

    private <T> ResponseEntity<T> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }

    private static double nz(Double v) {
        return v == null ? 0 : v;
    }

    private static String fmt(Double v) {
        return v == null ? "0" : String.format("%.0f", v);
    }
}
