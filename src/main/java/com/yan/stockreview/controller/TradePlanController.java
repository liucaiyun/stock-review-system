package com.yan.stockreview.controller;

import com.yan.stockreview.dto.PlanView;
import com.yan.stockreview.dto.TradePlanView;
import com.yan.stockreview.entity.TradePlan;
import com.yan.stockreview.service.TradePlanService;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/plans")
public class TradePlanController {

    private final TradePlanService tradePlanService;

    public TradePlanController(TradePlanService tradePlanService) {
        this.tradePlanService = tradePlanService;
    }

    @GetMapping
    public List<PlanView> list(@RequestParam(defaultValue = "OPEN") String status) {
        return tradePlanService.list(status);
    }

    @GetMapping("/{id}")
    public PlanView get(@PathVariable Long id) {
        return tradePlanService.get(id);
    }

    @PostMapping
    public TradePlanView save(@RequestBody TradePlan plan) {
        return TradePlanView.of(tradePlanService.save(plan));
    }

    @PutMapping("/{id}")
    public TradePlanView update(@PathVariable Long id, @RequestBody TradePlan plan) {
        plan.setId(id);
        return TradePlanView.of(tradePlanService.save(plan));
    }

    @PostMapping("/{id}/close")
    public TradePlanView close(@PathVariable Long id, @RequestBody(required = false) Map<String, String> body) {
        String note = body == null ? null : body.get("note");
        return TradePlanView.of(tradePlanService.close(id, note));
    }

    /** 把一笔已录入的买入成交挂到这条计划上（完成「计划 → 成交」闭环） */
    @PostMapping("/{id}/attach-trade")
    public TradePlanView attachTrade(@PathVariable Long id, @RequestParam Long tradeId) {
        return TradePlanView.of(tradePlanService.attachTrade(id, tradeId));
    }

    @PostMapping("/close-code")
    public TradePlanView closeByCode(@RequestParam String code,
                                     @RequestBody(required = false) Map<String, String> body) {
        String note = body == null ? null : body.get("note");
        return TradePlanView.of(tradePlanService.closeByCode(code, note));
    }

    @DeleteMapping("/{id}")
    public Map<String, Boolean> delete(@PathVariable Long id) {
        tradePlanService.delete(id);
        return Map.of("ok", true);
    }
}
