package com.yan.stockreview.repository;

import com.yan.stockreview.entity.SimCandidate;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SimCandidateRepository extends JpaRepository<SimCandidate, Long> {

    List<SimCandidate> findByAccountIdAndPoolDateOrderByScoreDesc(Long accountId, LocalDate poolDate);

    Optional<SimCandidate> findByAccountIdAndPoolDateAndCode(Long accountId, LocalDate poolDate, String code);

    void deleteByAccountIdAndPoolDate(Long accountId, LocalDate poolDate);

    long countByAccountIdAndPoolDate(Long accountId, LocalDate poolDate);
}
