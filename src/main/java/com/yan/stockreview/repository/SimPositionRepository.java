package com.yan.stockreview.repository;

import com.yan.stockreview.entity.SimPosition;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SimPositionRepository extends JpaRepository<SimPosition, Long> {

    List<SimPosition> findByAccountIdOrderByCodeAsc(Long accountId);

    Optional<SimPosition> findByAccountIdAndCode(Long accountId, String code);

    void deleteByAccountIdAndCode(Long accountId, String code);
}
