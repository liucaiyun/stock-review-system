package com.yan.stockreview.repository;

import com.yan.stockreview.entity.SimAccount;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SimAccountRepository extends JpaRepository<SimAccount, Long> {

    Optional<SimAccount> findByUsername(String username);

    boolean existsByUsername(String username);

    /** 按账户类型找（积存金账户自动定位；股票账户老数据 kind 为 null，不会命中） */
    Optional<SimAccount> findFirstByKindOrderByIdAsc(String kind);
}
