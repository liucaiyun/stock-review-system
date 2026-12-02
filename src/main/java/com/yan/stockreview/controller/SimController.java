package com.yan.stockreview.controller;

import com.yan.stockreview.entity.SimAccount;
import com.yan.stockreview.entity.SimCandidate;
import com.yan.stockreview.entity.SimDecision;
import com.yan.stockreview.entity.SimOrder;
import com.yan.stockreview.entity.SimPosition;
import com.yan.stockreview.entity.SimReport;
import com.yan.stockreview.repository.SimAccountRepository;
import com.yan.stockreview.repository.SimCandidateRepository;
import com.yan.stockreview.repository.SimDecisionRepository;
import com.yan.stockreview.repository.SimOrderRepository;
import com.yan.stockreview.repository.SimPositionRepository;
import com.yan.stockreview.repository.SimReportRepository;
import com.yan.stockreview.dto.QuoteSnapshot;
import com.yan.stockreview.market.QuoteClient;
import com.yan.stockreview.sim.AShareRules;
import com.yan.stockreview.sim.SimAiService;
import com.yan.stockreview.sim.SimAuthService;
import com.yan.stockreview.sim.SimDecisionService;
import com.yan.stockreview.sim.SimDecideLauncher;
import com.yan.stockreview.sim.SimMaintenanceService;
import com.yan.stockreview.sim.SimPoolService;
import com.yan.stockreview.sim.SimReportService;
import com.yan.stockreview.sim.SimTradingService;
import com.yan.stockreview.sim.SimRuleEngine;
import com.yan.stockreview.util.TradingCalendar;
import java.time.LocalDate;
import java.time.LocalDateTime;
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
 * 模拟盘接口。
 *
 * <p>除登录外，所有接口都要求 {@code X-Sim-Token} 头。
 * 这里没有用 Spring Security，是因为只有「登录/不登录」一条判断线，
 * 加一整套框架反而让代码难读——一个拦截方法足够，且逻辑一眼能看完。
 */
@RestController
@RequestMapping("/api/sim")
public class SimController {

    private final SimAuthService authService;
    private final SimDecisionService decisionService;
    private final SimTradingService tradingService;
    private final SimPoolService poolService;
    private final SimReportService reportService;
    private final SimAiService aiService;
    private final SimAccountRepository accountRepo;
    private final SimPositionRepository positionRepo;
    private final SimOrderRepository orderRepo;
    private final SimDecisionRepository decisionRepo;
    private final SimCandidateRepository candidateRepo;
    private final SimReportRepository reportRepo;
    private final SimMaintenanceService maintenanceService;
    private final QuoteClient quoteClient;
    private final SimDecideLauncher decideLauncher;

    public SimController(SimAuthService authService,
                         SimDecisionService decisionService,
                         SimTradingService tradingService,
                         SimPoolService poolService,
                         SimReportService reportService,
                         SimAiService aiService,
                         SimAccountRepository accountRepo,
                         SimPositionRepository positionRepo,
                         SimOrderRepository orderRepo,
                         SimDecisionRepository decisionRepo,
                         SimCandidateRepository candidateRepo,
                         SimReportRepository reportRepo,
                         SimMaintenanceService maintenanceService,
                         QuoteClient quoteClient,
                         SimDecideLauncher decideLauncher) {
        this.authService = authService;
        this.decisionService = decisionService;
        this.tradingService = tradingService;
        this.poolService = poolService;
        this.reportService = reportService;
        this.aiService = aiService;
        this.accountRepo = accountRepo;
        this.positionRepo = positionRepo;
        this.orderRepo = orderRepo;
        this.decisionRepo = decisionRepo;
        this.candidateRepo = candidateRepo;
        this.reportRepo = reportRepo;
        this.maintenanceService = maintenanceService;
        this.quoteClient = quoteClient;
        this.decideLauncher = decideLauncher;
    }

    // ---------- 认证 ----------

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(@RequestBody Map<String, String> body) {
        try {
            Map<String, Object> result = authService.login(body.get("username"), body.get("password"));
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", ex.getMessage()));
        }
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(@RequestHeader(value = "X-Sim-Token", required = false) String token) {
        authService.logout(token);
        return Map.of("ok", true);
    }

    @GetMapping("/me")
    public ResponseEntity<Map<String, Object>> me(
            @RequestHeader(value = "X-Sim-Token", required = false) String token) {
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accountId", s.accountId());
        m.put("username", s.username());
        m.put("displayName", s.displayName());
        return ResponseEntity.ok(m);
    }

    @PostMapping("/password")
    public ResponseEntity<Map<String, Object>> changePassword(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @RequestBody Map<String, String> body) {
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        try {
            authService.changePassword(s.accountId(), body.get("oldPassword"), body.get("newPassword"));
            return ResponseEntity.ok(Map.of("ok", true, "message", "密码已修改"));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    // ---------- 概览 ----------

    @GetMapping("/overview")
    public ResponseEntity<Map<String, Object>> overview(
            @RequestHeader(value = "X-Sim-Token", required = false) String token) {
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        Long accountId = s.accountId();
        SimAccount account = accountRepo.findById(accountId).orElse(null);
        if (account == null) {
            return ResponseEntity.badRequest().body(Map.of("message", "账户不存在"));
        }
        List<SimPosition> positions = positionRepo.findByAccountIdOrderByCodeAsc(accountId);

        // 持仓现价
        List<String> secids = positions.stream().map(SimPosition::getSecid)
                .filter(x -> x != null && !x.isBlank()).distinct().toList();
        Map<String, QuoteSnapshot> quoteMap = new LinkedHashMap<>();
        if (!secids.isEmpty()) {
            try {
                for (QuoteSnapshot q : quoteClient.fetchQuotes(secids)) {
                    if (q != null && q.code() != null) {
                        quoteMap.put(q.code(), q);
                    }
                }
            } catch (Exception ignored) {
                // 行情拿不到时用成本价兜底，页面照常显示
            }
        }

        double positionValue = 0;
        List<Map<String, Object>> posRows = new ArrayList<>();
        for (SimPosition p : positions) {
            QuoteSnapshot q = quoteMap.get(p.getCode());
            double price = q != null && q.price() != null ? q.price() : nz(p.getCostPrice());
            double value = price * nz(p.getShares());
            positionValue += value;
            double cost = nz(p.getCostAmount());
            double pnl = value - cost;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("code", p.getCode());
            row.put("name", p.getName());
            row.put("secid", p.getSecid());
            row.put("shares", p.getShares());
            row.put("availableShares", p.getAvailableShares());
            row.put("costPrice", p.getCostPrice());
            row.put("costAmount", p.getCostAmount());
            row.put("price", round3(price));
            row.put("pctChange", q != null ? q.pctChange() : null);
            row.put("value", round2(value));
            row.put("pnl", round2(pnl));
            row.put("pnlPct", cost > 0 ? round2(pnl / cost * 100) : 0);
            row.put("stopPrice", p.getStopPrice());
            row.put("industry", p.getIndustry());
            row.put("openDate", p.getOpenDate());
            row.put("locked", nz(p.getAvailableShares()) < nz(p.getShares()));
            posRows.add(row);
        }

        double cash = nz(account.getCash());
        double totalAsset = cash + positionValue;
        double initial = nz(account.getInitialCapital());

        // 最近一次报告作为「昨日净值」
        List<SimReport> recent = reportRepo.findByAccountIdOrderByReportDateDesc(accountId, PageRequest.of(0, 1));
        double prevAsset = recent.isEmpty() ? initial : nz(recent.get(0).getTotalAsset());
        double dayPnl = totalAsset - prevAsset;

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accountId", accountId);
        m.put("username", account.getUsername());
        m.put("displayName", account.getDisplayName());
        m.put("initialCapital", round2(initial));
        m.put("cash", round2(cash));
        m.put("positionValue", round2(positionValue));
        m.put("totalAsset", round2(totalAsset));
        m.put("dayPnl", round2(dayPnl));
        m.put("dayPnlPct", prevAsset > 0 ? round2(dayPnl / prevAsset * 100) : 0);
        m.put("totalPnl", round2(totalAsset - initial));
        m.put("totalReturnPct", initial > 0 ? round2((totalAsset / initial - 1) * 100) : 0);
        m.put("positionPct", totalAsset > 0 ? round2(positionValue / totalAsset * 100) : 0);
        m.put("positionCount", positions.size());
        m.put("positions", posRows);
        m.put("aiEnabled", aiService.available());
        m.put("aiModel", aiService.modelName());
        m.put("isTradingDay", TradingCalendar.isTradingDay(LocalDate.now()));
        m.put("inSession", inSession());
        m.put("serverTime", LocalDateTime.now().toString());
        m.put("settledOn", account.getSettledOn());
        return ResponseEntity.ok(m);
    }

    // ---------- 候选池 ----------

    @GetMapping("/pool")
    public ResponseEntity<Map<String, Object>> pool(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @RequestParam(defaultValue = "false") boolean refresh) {
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        List<SimCandidate> list = poolService.ensurePool(s.accountId(), refresh);
        List<Map<String, Object>> rows = new ArrayList<>();
        // 行业聚合：后端算一次，前端直接渲染。
        // 放前端算的话，"每个行业几只 / 共几个行业 / 最大集中度"这类数字容易和实际不一致，
        // 尤其是降级模式（行业缺失）时口径会各算各的。
        Map<String, Integer> industryCount = new LinkedHashMap<>();
        for (SimCandidate c : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", c.getCode());
            m.put("name", c.getName());
            m.put("industry", c.getIndustry());
            m.put("score", c.getScore());
            m.put("totalMarketCap", c.getTotalMarketCap());
            m.put("pe", c.getPe());
            m.put("pb", c.getPb());
            m.put("roe", c.getRoe());
            m.put("profitGrowth", c.getProfitGrowth());
            m.put("industryRank", c.getIndustryRank());
            m.put("industryPeerCount", c.getIndustryPeerCount());
            m.put("selectReason", c.getSelectReason());
            m.put("poolDate", c.getPoolDate());
            rows.add(m);

            String ind = (c.getIndustry() == null || c.getIndustry().isBlank())
                    ? "未分类" : c.getIndustry();
            industryCount.merge(ind, 1, Integer::sum);
        }
        // 行业列表按只数降序、同数按名称排序，方便前端直接按此顺序分组
        List<Map<String, Object>> industries = new ArrayList<>();
        industryCount.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey()))
                .forEach(e -> {
                    Map<String, Object> im = new LinkedHashMap<>();
                    im.put("name", e.getKey());
                    im.put("count", e.getValue());
                    industries.add(im);
                });
        int maxPerIndustry = industryCount.values().stream().mapToInt(Integer::intValue).max().orElse(0);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", rows.size());
        body.put("industryCount", industryCount.size());
        body.put("maxPerIndustry", maxPerIndustry);
        body.put("industries", industries);
        body.put("items", rows);
        return ResponseEntity.ok(body);
    }

    /** 单只票的规则判断（不交易，只看信号），用于池里点开看详情 */
    @GetMapping("/scan/{code}")
    public ResponseEntity<Map<String, Object>> scan(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @PathVariable String code) {
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        try {
            var parsed = com.yan.stockreview.market.MarketCodeUtil.parse(code);
            List<com.yan.stockreview.dto.KlineBar> bars = quoteClient.fetchKline(parsed.secid(), 180);
            if (bars == null || bars.size() < 60) {
                return ResponseEntity.badRequest().body(Map.of("message", "K线数据不足"));
            }
            SimRuleEngine.Verdict v = SimRuleEngine.evaluate(bars);
            if (v == null) {
                return ResponseEntity.badRequest().body(Map.of("message", "无法评估该股票"));
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", parsed.code());
            m.put("signal", v.signal());
            m.put("detail", v.detail());
            m.put("buyVotes", v.buyVotes());
            m.put("sellVotes", v.sellVotes());
            m.put("bullNames", v.bullNames());
            m.put("bearNames", v.bearNames());
            m.put("trendGate", v.trendGate());
            m.put("divergence", v.divergence());
            m.put("close", round3(v.close()));
            m.put("ma20", round3(v.ma20()));
            m.put("ma60", round3(v.ma60()));
            m.put("atr", round3(v.atr()));
            m.put("suggestStop", round3(SimRuleEngine.stopPrice(v.close(), v.atr())));
            return ResponseEntity.ok(m);
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    // ---------- 决策 ----------

    /**
     * 手动触发一轮决策（模拟 30 分钟定时的那一次）。
     *
     * <p>默认异步：立即返回 roundId（HTTP 202），用 GET /decide/result/{roundId} 轮询。
     * 冷启动首轮要几分钟，同步等待必然超时。旧脚本如需同步行为，传 ?sync=true。
     */
    @PostMapping("/decide")
    public ResponseEntity<Map<String, Object>> decide(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @RequestParam(defaultValue = "false") boolean sync) {
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        if (!sync) {
            String roundId = decideLauncher.submit(s.accountId());
            return ResponseEntity.accepted()
                    .body(Map.of("roundId", roundId, "status", "RUNNING"));
        }
        try {
            SimDecisionService.RoundResult r = decisionService.runRound(s.accountId(), false);
            return ResponseEntity.ok(roundResultToMap(r));
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    /** 轮询手动决策任务的结果 */
    @GetMapping("/decide/result/{roundId}")
    public ResponseEntity<Map<String, Object>> decideResult(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @PathVariable String roundId) {
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        SimDecideLauncher.TaskSnapshot snap = decideLauncher.poll(roundId);
        if (snap == null) {
            return ResponseEntity.status(404).body(Map.of("message", "任务不存在或已过期：" + roundId));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("roundId", snap.roundId());
        m.put("status", snap.status());
        if ("DONE".equals(snap.status())) {
            m.put("result", roundResultToMap(snap.result()));
        }
        if (snap.error() != null) {
            m.put("error", snap.error());
        }
        return ResponseEntity.ok(m);
    }

    private static Map<String, Object> roundResultToMap(SimDecisionService.RoundResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ran", r.ran());
        m.put("skippedReason", r.skippedReason());
        m.put("scanned", r.scanned());
        m.put("buyCount", r.buyCount());
        m.put("sellCount", r.sellCount());
        m.put("holdCount", r.holdCount());
        m.put("actions", r.actions());
        m.put("elapsedMs", r.elapsedMs());
        return m;
    }

    /** 决策时间线（含不操作记录） */
    @GetMapping("/decisions")
    public ResponseEntity<Map<String, Object>> decisions(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @RequestParam(required = false) String date,
            @RequestParam(defaultValue = "100") int limit) {
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        List<SimDecision> list;
        if (date != null && !date.isBlank()) {
            list = decisionRepo.findByAccountIdAndTradeDateOrderByDecideTimeAsc(
                    s.accountId(), LocalDate.parse(date));
        } else {
            list = decisionRepo.findByAccountIdOrderByDecideTimeDesc(
                    s.accountId(), PageRequest.of(0, Math.min(limit, 500)));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (SimDecision d : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", d.getId());
            m.put("time", d.getDecideTime() == null ? null : d.getDecideTime().toString());
            m.put("trigger", d.getTrigger());
            m.put("engine", d.getEngine());
            m.put("action", d.getAction());
            m.put("code", d.getCode());
            m.put("name", d.getName());
            m.put("price", d.getPrice());
            m.put("shares", d.getShares());
            m.put("basis", d.getBasis());
            m.put("reason", d.getReason());
            m.put("executed", d.getExecuted());
            m.put("rejectReason", d.getRejectReason());
            m.put("orderId", d.getOrderId());
            m.put("scannedCount", d.getScannedCount());
            rows.add(m);
        }
        return ResponseEntity.ok(Map.of("size", rows.size(), "items", rows));
    }

    // ---------- 订单 ----------

    @GetMapping("/orders")
    public ResponseEntity<Map<String, Object>> orders(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @RequestParam(required = false) String date,
            @RequestParam(defaultValue = "100") int limit) {
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        List<SimOrder> list;
        if (date != null && !date.isBlank()) {
            list = orderRepo.findByAccountIdAndTradeDateOrderByTradeTimeAsc(
                    s.accountId(), LocalDate.parse(date));
        } else {
            list = orderRepo.findByAccountIdOrderByTradeTimeDesc(
                    s.accountId(), PageRequest.of(0, Math.min(limit, 500)));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        double feeSum = 0;
        for (SimOrder o : list) {
            feeSum += nz(o.getTotalFee());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", o.getId());
            m.put("time", o.getTradeTime() == null ? null : o.getTradeTime().toString());
            m.put("code", o.getCode());
            m.put("name", o.getName());
            m.put("direction", o.getDirection());
            m.put("orderPrice", o.getOrderPrice());
            m.put("fillPrice", o.getFillPrice());
            m.put("shares", o.getShares());
            m.put("amount", o.getAmount());
            m.put("commission", o.getCommission());
            m.put("stampTax", o.getStampTax());
            m.put("transferFee", o.getTransferFee());
            m.put("slippageCost", o.getSlippageCost());
            m.put("totalFee", o.getTotalFee());
            m.put("netCashFlow", o.getNetCashFlow());
            m.put("realizedPnl", o.getRealizedPnl());
            m.put("cashAfter", o.getCashAfter());
            m.put("totalAssetAfter", o.getTotalAssetAfter());
            m.put("codeValueAfter", o.getCodeValueAfter());
            m.put("codePctAfter", o.getCodePctAfter());
            m.put("positionPctAfter", o.getPositionPctAfter());
            m.put("source", o.getSource());
            m.put("note", o.getNote());
            rows.add(m);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("size", rows.size());
        result.put("feeSum", round2(feeSum));
        result.put("items", rows);
        return ResponseEntity.ok(result);
    }

    /** 手工下单（方向 BUY/SELL，股数，可选价格留给按市价成交） */
    @PostMapping("/order")
    public ResponseEntity<Map<String, Object>> manualOrder(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @RequestBody Map<String, Object> body) {
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        try {
            String code = String.valueOf(body.get("code")).trim();
            String direction = String.valueOf(body.get("direction")).toUpperCase();
            double shares = Double.parseDouble(String.valueOf(body.get("shares")));
            // 可选理由：会写进成交记录和成交通知邮件，方便事后复盘「当时为什么动」
            String note = body.get("note") == null ? "" : String.valueOf(body.get("note")).trim();
            if (note.isEmpty()) {
                note = "手工下单";
            }
            var parsed = com.yan.stockreview.market.MarketCodeUtil.parse(code);

            SimTradingService.Fill fill;
            if ("BUY".equals(direction)) {
                String name = quoteClient.fetchName(parsed.secid());
                fill = tradingService.buy(s.accountId(), parsed.code(), name, parsed.secid(),
                        shares, "MANUAL", null, note);
            } else if ("SELL".equals(direction)) {
                fill = tradingService.sell(s.accountId(), parsed.code(), shares, "MANUAL", null, note);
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
            m.put("shares", o.getShares());
            m.put("amount", o.getAmount());
            m.put("totalFee", o.getTotalFee());
            m.put("message", String.format("成交 %s 股 @%.3f，费用 %.2f 元",
                    fmt(o.getShares()), nz(o.getFillPrice()), nz(o.getTotalFee())));
            return ResponseEntity.ok(m);
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    // ---------- 报告 ----------

    @GetMapping("/reports")
    public ResponseEntity<Map<String, Object>> reports(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @RequestParam(defaultValue = "30") int limit) {
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        List<SimReport> list = reportRepo.findByAccountIdOrderByReportDateDesc(
                s.accountId(), PageRequest.of(0, Math.min(limit, 200)));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (SimReport r : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("reportDate", r.getReportDate());
            m.put("totalAsset", r.getTotalAsset());
            m.put("dayPnl", r.getDayPnl());
            m.put("dayPnlPct", r.getDayPnlPct());
            m.put("totalReturnPct", r.getTotalReturnPct());
            m.put("buyCount", r.getBuyCount());
            m.put("sellCount", r.getSellCount());
            m.put("decisionCount", r.getDecisionCount());
            m.put("holdCount", r.getHoldCount());
            m.put("totalFee", r.getTotalFee());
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
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        LocalDate d = LocalDate.parse(date);
        SimReport r = reportRepo.findByAccountIdAndReportDate(s.accountId(), d).orElse(null);
        if (r == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", d + " 还没有报告，可点击「立即生成」"));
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
        m.put("decisionCount", r.getDecisionCount());
        m.put("holdCount", r.getHoldCount());
        m.put("rejectCount", r.getRejectCount());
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
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        try {
            LocalDate d = LocalDate.now();
            if (body != null && body.get("date") != null) {
                d = LocalDate.parse(String.valueOf(body.get("date")));
            }
            SimReport r = reportService.generate(s.accountId(), d);
            return ResponseEntity.ok(Map.of("ok", true, "reportDate", r.getReportDate(),
                    "message", d + " 报告已生成"));
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    // ---------- 规则说明（给前端展示） ----------

    /**
     * AI 连通性自检。设置页的「测试连接」按钮调它。
     *
     * <p>存在的理由：界面显示「AI 已接入」只代表配置里读到了 key，
     * 不代表 key 能过认证。没有这个检查，401 会一直藏着，直到某天决策时才在日志里暴露。
     */
    @GetMapping("/ai/test")
    public ResponseEntity<Map<String, Object>> testAi(
            @RequestHeader(value = "X-Sim-Token", required = false) String token) {
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        SimAiService.HealthCheck hc = aiService.testConnection();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", hc.ok());
        m.put("message", hc.message());
        m.put("detail", hc.detail());
        m.put("keySource", aiService.keySource());
        m.put("model", aiService.modelName());
        // 供应商与配置一致性：避免「换了 url 忘了改 model」这类难排查的错配
        m.put("provider", aiService.providerLabel());
        m.put("configWarning", aiService.configWarning());
        return ResponseEntity.ok(m);
    }

    @GetMapping("/rules")
    public Map<String, Object> rules() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("lotSize", AShareRules.LOT_SIZE);
        m.put("commissionRate", "万 2.5（最低 5 元）");
        m.put("stampTax", "卖出 0.05%");
        m.put("transferFee", "双边 0.001%");
        m.put("slippage", "单边 0.05%");
        m.put("resonance", "6 因子中至少 2 项同向");
        m.put("trendGate", "MA20 > MA60 且收盘 > MA20");
        m.put("divergence", "振幅 > 8% 且实体 < 2% 视为分歧日，不建仓");
        m.put("tPlus1", "当日买入次日可卖");
        m.put("schedule", "交易时段 9:30-11:30 / 13:00-15:00，每 30 分钟一轮");
        return m;
    }

    /**
     * 重置模拟盘：清空持仓、订单、决策、候选池、报告，资金恢复初始本金。
     *
     * <p>只删 sim_ 开头的表，<b>不碰真实持仓与自选</b>（watch_stock / trade_record 等）。
     * 要求请求体里带 {@code confirm: "RESET"}，避免误点一次就把所有历史清掉——
     * 模拟盘的历史记录是唯一能用来检验纪律的样本，删掉就补不回来了。
     */
    @PostMapping("/reset")
    public ResponseEntity<Map<String, Object>> reset(
            @RequestHeader(value = "X-Sim-Token", required = false) String token,
            @RequestBody(required = false) Map<String, Object> body) {
        SimAuthService.Session s = authService.verify(token);
        if (s == null) {
            return unauthorized();
        }
        if (body == null || !"RESET".equals(String.valueOf(body.get("confirm")))) {
            return ResponseEntity.badRequest().body(Map.of("message",
                    "需要确认：请求体带 {\"confirm\":\"RESET\"}"));
        }
        try {
            double capital = maintenanceService.reset(s.accountId());
            return ResponseEntity.ok(Map.of("ok", true,
                    "message", "模拟盘已重置，资金恢复 " + capital + " 元"));
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    // ---------- 工具 ----------

    private boolean inSession() {
        LocalDateTime now = LocalDateTime.now();
        if (!TradingCalendar.isTradingDay(now.toLocalDate())) {
            return false;
        }
        var t = now.toLocalTime();
        boolean morning = !t.isBefore(java.time.LocalTime.of(9, 30)) && !t.isAfter(java.time.LocalTime.of(11, 30));
        boolean afternoon = !t.isBefore(java.time.LocalTime.of(13, 0)) && !t.isAfter(java.time.LocalTime.of(15, 0));
        return morning || afternoon;
    }

    private <T> ResponseEntity<T> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }

    private static double nz(Double v) {
        return v == null ? 0 : v;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private static String fmt(Double v) {
        return v == null ? "0" : String.format("%.0f", v);
    }
}
