package com.yan.stockreview.repository;

import com.yan.stockreview.entity.SignalSnapshot;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SignalSnapshotRepository extends JpaRepository<SignalSnapshot, Long> {

    Optional<SignalSnapshot> findByTradeDateAndCodeAndStrategySet(
            LocalDate tradeDate, String code, String strategySet);

    List<SignalSnapshot> findByTradeDateOrderByBuyCountDescSellCountDesc(LocalDate tradeDate);

    List<SignalSnapshot> findByCodeOrderByTradeDateDesc(String code);

    List<SignalSnapshot> findByTradeDateBetweenOrderByTradeDateAsc(
            LocalDate from, LocalDate to);

    long countByTradeDate(LocalDate tradeDate);
}
