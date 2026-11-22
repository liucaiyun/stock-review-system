package com.yan.stockreview.repository;

import com.yan.stockreview.entity.SimDecision;
import java.time.LocalDate;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface SimDecisionRepository extends JpaRepository<SimDecision, Long> {

    List<SimDecision> findByAccountIdOrderByDecideTimeDesc(Long accountId, Pageable pageable);

    List<SimDecision> findByAccountIdAndTradeDateOrderByDecideTimeAsc(Long accountId, LocalDate tradeDate);

    List<SimDecision> findByAccountIdAndTradeDateAndAction(Long accountId, LocalDate tradeDate, String action);

    /** 当日是否已经有过某只票的某种动作（防同一轮重复下单） */
    @Query("select count(d) from SimDecision d where d.accountId = ?1 and d.tradeDate = ?2 "
            + "and d.code = ?3 and d.action = ?4 and d.executed = true")
    long countExecuted(Long accountId, LocalDate tradeDate, String code, String action);

    /** 最近一次决策时间，用于判断是否刚跑过 */
    @Query("select max(d.decideTime) from SimDecision d where d.accountId = ?1")
    java.time.LocalDateTime lastDecideTime(Long accountId);
}
