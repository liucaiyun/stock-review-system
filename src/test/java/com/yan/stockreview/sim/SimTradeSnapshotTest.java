package com.yan.stockreview.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.yan.stockreview.dto.QuoteSnapshot;
import com.yan.stockreview.entity.SimAccount;
import com.yan.stockreview.entity.SimOrder;
import com.yan.stockreview.entity.SimPosition;
import com.yan.stockreview.market.QuoteClient;
import com.yan.stockreview.repository.SimAccountRepository;
import com.yan.stockreview.repository.SimOrderRepository;
import com.yan.stockreview.repository.SimPositionRepository;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

/**
 * 成交那一刻的仓位快照。
 *
 * <p>为什么用快照而不是发邮件时现算：邮件可能延迟半小时，期间又成交了别的单，
 * 事后算出来的「仓位」已经不是这笔交易当时的处境。这里锁住三件事：
 * 现金扣对了、该票市值按成交价算、占比用的是「成交后总资产」。
 */
class SimTradeSnapshotTest {

    private final SimAccountRepository accountRepo = mock(SimAccountRepository.class);
    private final SimPositionRepository positionRepo = mock(SimPositionRepository.class);
    private final SimOrderRepository orderRepo = mock(SimOrderRepository.class);
    private final QuoteClient quoteClient = mock(QuoteClient.class);
    /** 测试里不需要真发通知，事件发布用空实现 */
    private final ApplicationEventPublisher events = event -> { };

    private SimAccount account(double cash) {
        SimAccount a = new SimAccount();
        a.setId(1L);
        a.setCash(cash);
        a.setInitialCapital(100000.0);
        return a;
    }

    private QuoteSnapshot quote(String code, String secid, double price) {
        return new QuoteSnapshot(code, code, secid, "SH", price, 0.0, 0.0, null, null);
    }

    @Test
    void stockBuyRecordsCashPositionWeightAndTotalPosition() {
        SimAccount account = account(100000.0);
        when(accountRepo.findById(1L)).thenReturn(Optional.of(account));
        when(positionRepo.findByAccountIdAndCode(1L, "600519")).thenReturn(Optional.empty());
        QuoteSnapshot q = quote("600519", "1.600519", 10.0);
        when(quoteClient.fetchQuotes(anyList(), eq(true))).thenReturn(List.of(q));
        when(quoteClient.fetchQuotes(anyList())).thenReturn(List.of(q));

        AtomicReference<SimPosition> saved = new AtomicReference<>();
        when(positionRepo.save(any(SimPosition.class))).thenAnswer(inv -> {
            saved.set(inv.getArgument(0));
            return inv.getArgument(0);
        });
        when(positionRepo.findByAccountIdOrderByCodeAsc(1L))
                .thenAnswer(inv -> saved.get() == null ? List.of() : List.of(saved.get()));

        SimTradingService service = new SimTradingService(accountRepo, positionRepo, orderRepo, quoteClient, events);
        SimTradingService.Fill fill = service.buy(1L, "600519", "贵州茅台", "1.600519",
                100, "MANUAL", null, "测试");
        SimOrder o = fill.order();

        // 10.0 报价 + 滑点 → 10.005 × 100 股，佣金最低 5 元
        assertEquals(98994.49, o.getCashAfter(), 1e-9, "成交后现金必须等于本金扣掉含费成本");
        assertEquals(1000.00, o.getCodeValueAfter(), 1e-9, "该票市值按成交价（10.0）算，不按含滑点成本价");
        assertEquals(99994.49, o.getTotalAssetAfter(), 1e-9);
        assertEquals(1.0, o.getCodePctAfter(), 1e-9);
        assertEquals(1.0, o.getPositionPctAfter(), 1e-9);
    }

    @Test
    void stockSellOfLastPositionRecordsClearedState() {
        SimAccount account = account(98994.49);
        when(accountRepo.findById(1L)).thenReturn(Optional.of(account));
        SimPosition pos = new SimPosition();
        pos.setAccountId(1L);
        pos.setCode("600519");
        pos.setName("贵州茅台");
        pos.setSecid("1.600519");
        pos.setShares(100.0);
        pos.setAvailableShares(100.0);
        pos.setCostAmount(1005.51);
        pos.setCostPrice(10.0551);
        when(positionRepo.findByAccountIdAndCode(1L, "600519")).thenReturn(Optional.of(pos));
        QuoteSnapshot q = quote("600519", "1.600519", 10.0);
        when(quoteClient.fetchQuotes(anyList(), eq(true))).thenReturn(List.of(q));
        when(quoteClient.fetchQuotes(anyList())).thenReturn(List.of(q));
        when(positionRepo.findByAccountIdOrderByCodeAsc(1L)).thenReturn(List.of());

        SimTradingService service = new SimTradingService(accountRepo, positionRepo, orderRepo, quoteClient, events);
        SimTradingService.Fill fill = service.sell(1L, "600519", 100, "MANUAL", null, "测试");
        SimOrder o = fill.order();

        assertEquals(0.0, o.getCodeValueAfter(), 1e-9, "清仓后该票市值必须是 0");
        assertEquals(0.0, o.getCodePctAfter(), 1e-9);
        assertEquals(0.0, o.getPositionPctAfter(), 1e-9);
        assertEquals(o.getCashAfter(), o.getTotalAssetAfter(), 1e-9, "空仓时总资产 = 现金");
    }

    @Test
    void goldBuyRecordsGramValueAndShareOfAccount() {
        SimGoldService goldService = mock(SimGoldService.class);
        when(goldService.enabled()).thenReturn(true);
        when(goldService.sessionCheck()).thenReturn(false);
        when(goldService.spreadPct()).thenReturn(0.8);
        when(goldService.minGram()).thenReturn(1.0);
        when(goldService.quote()).thenReturn(quote("GOLD", "GOLD.AUTD", 780.0));

        SimAccount account = account(100000.0);
        when(accountRepo.findById(1L)).thenReturn(Optional.of(account));
        when(positionRepo.findByAccountIdAndCode(1L, AShareRules.GOLD_CODE)).thenReturn(Optional.empty());
        when(positionRepo.save(any(SimPosition.class))).thenAnswer(inv -> inv.getArgument(0));

        SimGoldTradingService service = new SimGoldTradingService(
                goldService, accountRepo, positionRepo, orderRepo, events);
        SimGoldTradingService.Fill fill = service.buy(1L, 2, "MANUAL", "定投加仓");
        SimOrder o = fill.order();

        // 780 × 1.004 = 783.12，2 克 → 1566.24 元
        assertEquals(98433.76, o.getCashAfter(), 1e-9);
        assertEquals(1560.00, o.getCodeValueAfter(), 1e-9, "黄金市值按参考价 × 克数算");
        assertEquals(99993.76, o.getTotalAssetAfter(), 1e-9);
        assertEquals(1.56, o.getCodePctAfter(), 1e-9);
        assertEquals(1.56, o.getPositionPctAfter(), 1e-9);
    }
}
