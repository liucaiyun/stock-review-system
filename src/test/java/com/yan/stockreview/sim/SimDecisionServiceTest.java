package com.yan.stockreview.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yan.stockreview.entity.SimAccount;
import com.yan.stockreview.entity.SimCandidate;
import com.yan.stockreview.entity.SimPosition;
import com.yan.stockreview.market.QuoteClient;
import com.yan.stockreview.repository.SimAccountRepository;
import com.yan.stockreview.repository.SimCandidateRepository;
import com.yan.stockreview.repository.SimDecisionRepository;
import com.yan.stockreview.repository.SimOrderRepository;
import com.yan.stockreview.repository.SimPositionRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 决策服务的并发安全与盘前预热行为。
 *
 * <p>守两条红线：
 * <ol>
 *   <li><b>重入保护</b>：定时任务和手动 /decide 并发触发时，一轮在跑，另一轮必须被
 *       拒绝而不是干等或并发执行。否则两轮各自走完「评估 → 买入」，会重复建仓。</li>
 *   <li><b>预热范围</b>：盘前预热只拉「会被评估的前 maxEvaluate 只 + 持仓」的 K 线，
 *       不浪费请求，也不遗漏持仓（卖出的 SELL 信号判断需要 K 线）。</li>
 * </ol>
 */
class SimDecisionServiceTest {

    private SimAccountRepository accountRepo;
    private SimPositionRepository positionRepo;
    private SimOrderRepository orderRepo;
    private SimDecisionRepository decisionRepo;
    private SimCandidateRepository candidateRepo;
    private SimTradingService tradingService;
    private SimPoolService poolService;
    private SimAiService aiService;
    private QuoteClient quoteClient;

    private SimDecisionService service;

    @BeforeEach
    void setUp() {
        accountRepo = mock(SimAccountRepository.class);
        positionRepo = mock(SimPositionRepository.class);
        orderRepo = mock(SimOrderRepository.class);
        decisionRepo = mock(SimDecisionRepository.class);
        candidateRepo = mock(SimCandidateRepository.class);
        tradingService = mock(SimTradingService.class);
        poolService = mock(SimPoolService.class);
        aiService = mock(SimAiService.class);
        quoteClient = mock(QuoteClient.class);
        service = new SimDecisionService(accountRepo, positionRepo, orderRepo, decisionRepo,
                candidateRepo, tradingService, poolService, aiService, quoteClient);
    }

    @Test
    void concurrentRoundIsRejected() throws Exception {
        // 第一轮拿到锁后，在账户查询里停 500ms，保证并发窗口内锁始终被持有。
        // 第一轮后续走到哪一步无所谓——本测试只关心锁，不关心业务路径。
        doAnswer(inv -> {
            Thread.sleep(500);
            return Optional.of(new SimAccount());
        }).when(accountRepo).findById(anyLong());
        when(poolService.ensurePool(anyLong(), anyBoolean())).thenReturn(List.of());

        ExecutorService es = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch latch = new CountDownLatch(1);
            Callable<SimDecisionService.RoundResult> task =
                    () -> { latch.await(); return service.runRound(1L, false); };
            Future<SimDecisionService.RoundResult> f1 = es.submit(task);
            Future<SimDecisionService.RoundResult> f2 = es.submit(task);
            latch.countDown();

            SimDecisionService.RoundResult r1 = f1.get(30, TimeUnit.SECONDS);
            SimDecisionService.RoundResult r2 = f2.get(30, TimeUnit.SECONDS);

            long rejected = List.of(r1, r2).stream()
                    .filter(r -> !r.ran() && "上一轮决策尚未结束".equals(r.skippedReason()))
                    .count();
            assertEquals(1, rejected, "并发触发两轮时，必须且只能有一轮被拒绝");
        } finally {
            es.shutdownNow();
        }
    }

    @Test
    void prewarmPoolAlsoWarmsPositionKlines() {
        // 池内前 maxEvaluate 只 + 全部持仓，都会被预热到
        when(poolService.ensurePool(anyLong(), anyBoolean())).thenReturn(List.of(
                cand("1.600001"), cand("0.000002"), cand("1.600003")));
        when(positionRepo.findByAccountIdOrderByCodeAsc(anyLong()))
                .thenReturn(List.of(pos("0.000009")));
        ReflectionTestUtils.setField(service, "maxEvaluate", 20);

        int size = service.prewarmPool(1L);

        assertEquals(3, size, "预热返回的应是池大小");
        verify(quoteClient, times(4)).fetchKline(anyString(), eq(180));
    }

    @Test
    void prewarmOnlyWarmsEvaluableSliceOfPool() {
        // 池有 5 只但 maxEvaluate=2：第 3~5 只根本不会被评估，不应浪费请求
        List<SimCandidate> pool = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            pool.add(cand("1.60000" + i));
        }
        when(poolService.ensurePool(anyLong(), anyBoolean())).thenReturn(pool);
        when(positionRepo.findByAccountIdOrderByCodeAsc(anyLong())).thenReturn(List.of());
        ReflectionTestUtils.setField(service, "maxEvaluate", 2);

        service.prewarmPool(1L);

        verify(quoteClient, times(2)).fetchKline(anyString(), eq(180));
    }

    private static SimCandidate cand(String secid) {
        SimCandidate c = new SimCandidate();
        c.setSecid(secid);
        return c;
    }

    private static SimPosition pos(String secid) {
        SimPosition p = new SimPosition();
        p.setSecid(secid);
        return p;
    }
}
