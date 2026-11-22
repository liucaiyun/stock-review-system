package com.yan.stockreview.repository;

import com.yan.stockreview.entity.SimAccount;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SimAccountRepository extends JpaRepository<SimAccount, Long> {

    Optional<SimAccount> findByUsername(String username);

    boolean existsByUsername(String username);
}
