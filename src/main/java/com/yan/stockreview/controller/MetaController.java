package com.yan.stockreview.controller;

import com.yan.stockreview.service.WatchlistService;
import com.yan.stockreview.strategy.StrategyEngine;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 前后端共享的阈值常量。
 *
 * <p>这些数字原本散落在后端比较和前端文案里（-8%、振幅 8%/实体 2%、RSI 30/70、放量 1.5 倍……），
 * 后端改一处前端文案就开始骗人。统一从这里取，前端只负责展示。
 */
@RestController
@RequestMapping("/api/meta")
public class MetaController {

    @GetMapping("/constants")
    public Map<String, Object> constants() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("divergenceAmpPct", StrategyEngine.DIVERGENCE_AMP_PCT);
        m.put("divergenceBodyPct", StrategyEngine.DIVERGENCE_BODY_PCT);
        m.put("limitUpGapPct", Math.round(StrategyEngine.LIMIT_UP_GAP * 1000) / 10.0);
        m.put("minSamples", StrategyEngine.MIN_SAMPLES);
        m.put("rsiOversold", (int) StrategyEngine.RSI_OVERSOLD);
        m.put("rsiOverbought", (int) StrategyEngine.RSI_OVERBOUGHT);
        m.put("volumeMultiple", StrategyEngine.VOLUME_MULTIPLE);
        m.put("baselineEveryDays", StrategyEngine.BASELINE_EVERY_DAYS);
        m.put("defaultStopPct", WatchlistService.DEFAULT_STOP_PCT);
        m.put("defaultStopPctEtf", WatchlistService.DEFAULT_STOP_PCT_ETF);
        return m;
    }
}
