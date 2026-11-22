package com.yan.stockreview.controller;

import com.yan.stockreview.service.SignalSnapshotService;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 信号快照：把每天算出的判断存下来，事后验证准不准。 */
@RestController
@RequestMapping("/api/signals")
public class SignalSnapshotController {

    private final SignalSnapshotService service;

    public SignalSnapshotController(SignalSnapshotService service) {
        this.service = service;
    }

    /** 某一天的信号（默认今天）；同时给出买/卖结论的计数。 */
    @GetMapping("/daily")
    public Map<String, Object> daily(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return service.daily(date);
    }

    /** 单只股票的历史信号。 */
    @GetMapping("/history")
    public Map<String, Object> history(@RequestParam String code,
                                       @RequestParam(defaultValue = "60") int limit) {
        return service.history(code, limit);
    }

    /** 信号实际结果：次日/5 日胜率与平均收益，用来验证策略是不是真的有方向性。 */
    @GetMapping("/outcome")
    public Map<String, Object> outcome(@RequestParam(defaultValue = "180") int days) {
        return service.outcomeStats(days);
    }
}
