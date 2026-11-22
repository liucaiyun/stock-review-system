package com.yan.stockreview.repository;

import com.yan.stockreview.entity.SimReport;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SimReportRepository extends JpaRepository<SimReport, Long> {

    Optional<SimReport> findByAccountIdAndReportDate(Long accountId, LocalDate reportDate);

    List<SimReport> findByAccountIdOrderByReportDateDesc(Long accountId, Pageable pageable);

    List<SimReport> findByAccountIdOrderByReportDateAsc(Long accountId);
}
