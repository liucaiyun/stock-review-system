package com.yan.stockreview.repository;

import com.yan.stockreview.entity.SimOrder;
import java.time.LocalDate;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface SimOrderRepository extends JpaRepository<SimOrder, Long> {

    List<SimOrder> findByAccountIdOrderByTradeTimeDesc(Long accountId, Pageable pageable);

    List<SimOrder> findByAccountIdAndTradeDateOrderByTradeTimeAsc(Long accountId, LocalDate tradeDate);

    List<SimOrder> findByAccountIdAndTradeDate(Long accountId, LocalDate tradeDate);

    /** 某账户近 N 天的成交，用于报告与统计 */
    List<SimOrder> findByAccountIdAndTradeDateGreaterThanEqualOrderByTradeTimeDesc(Long accountId, LocalDate from);

    @Query("select count(o) from SimOrder o where o.accountId = ?1 and o.code = ?2")
    long countByAccountAndCode(Long accountId, String code);

    @Query("select coalesce(sum(o.totalFee), 0) from SimOrder o where o.accountId = ?1")
    Double sumFee(Long accountId);

    /** 某账户累计已实现盈亏（积存金账户用来显示「赎回赚了多少」） */
    @Query("select coalesce(sum(o.realizedPnl), 0) from SimOrder o where o.accountId = ?1")
    Double sumRealizedPnl(Long accountId);
}
