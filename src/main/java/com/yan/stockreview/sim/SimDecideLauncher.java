package com.yan.stockreview.sim;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 手动决策的异步执行器。
 *
 * <p>为什么决策不能同步等：冷启动首轮要「选池 + 拉K线 + AI 决策」，实测超过 5 分钟，
 * 任何 HTTP 调用方（前端、curl 脚本）都会超时。所以 POST /decide 只负责提交任务、
 * 立即返回 roundId，结果用 GET /decide/result/{roundId} 轮询。
 *
 * <p>单线程执行：手动触发天然排队，再加上 {@link SimDecisionService#runRound} 自己的
 * 重入锁，双层保护下不存在并发建仓的可能。
 *
 * <p>已完成的任务保留最近 {@value #MAX_KEPT} 个，前端轮询慢几拍也能拿到结果；
 * 超过上限后清理已完成的旧任务，进行中的任务永不被清理。
 */
@Service
public class SimDecideLauncher {

    private static final Logger log = LoggerFactory.getLogger(SimDecideLauncher.class);
    private static final int MAX_KEPT = 20;

    /** 任务快照：RUNNING / DONE / FAILED */
    public record TaskSnapshot(
            String roundId, String status,
            SimDecisionService.RoundResult result, String error) {}

    private final SimDecisionService decisionService;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "sim-decide-manual");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, CompletableFuture<SimDecisionService.RoundResult>> tasks =
            new ConcurrentHashMap<>();

    public SimDecideLauncher(SimDecisionService decisionService) {
        this.decisionService = decisionService;
    }

    /** 提交一轮手动决策，立即返回 roundId */
    public String submit(Long accountId) {
        String roundId = UUID.randomUUID().toString().substring(0, 8);
        CompletableFuture<SimDecisionService.RoundResult> future = CompletableFuture.supplyAsync(
                () -> decisionService.runRound(accountId, false), executor);
        tasks.put(roundId, future);
        future.whenComplete((r, ex) -> {
            if (ex != null) {
                log.warn("手动决策任务失败 roundId={}：{}", roundId, ex.getMessage());
            } else {
                log.info("手动决策任务完成 roundId={} ran={} 耗时={}ms",
                        roundId, r.ran(), r.elapsedMs());
            }
            evictIfNeeded();
        });
        return roundId;
    }

    /** 查询任务状态；roundId 不存在返回 null */
    public TaskSnapshot poll(String roundId) {
        CompletableFuture<SimDecisionService.RoundResult> f = tasks.get(roundId);
        if (f == null) {
            return null;
        }
        if (!f.isDone()) {
            return new TaskSnapshot(roundId, "RUNNING", null, null);
        }
        try {
            return new TaskSnapshot(roundId, "DONE", f.join(), null);
        } catch (Exception ex) {
            String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            return new TaskSnapshot(roundId, "FAILED", null, msg);
        }
    }

    private void evictIfNeeded() {
        if (tasks.size() <= MAX_KEPT) {
            return;
        }
        tasks.entrySet().removeIf(e -> e.getValue().isDone() && tasks.size() > MAX_KEPT);
    }
}
