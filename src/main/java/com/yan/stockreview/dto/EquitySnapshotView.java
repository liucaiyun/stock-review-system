package com.yan.stockreview.dto;

import com.yan.stockreview.entity.EquitySnapshot;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 净值快照的对外视图：不暴露 JPA 乐观锁 version。 */
public record EquitySnapshotView(
        Long id,
        LocalDate snapDate,
        Double totalAsset,
        Double positionValue,
        Double cash,
        Double cashFlow,
        String note,
        LocalDateTime createdAt
) {
    public static EquitySnapshotView of(EquitySnapshot s) {
        if (s == null) {
            return null;
        }
        return new EquitySnapshotView(s.getId(), s.getSnapDate(), s.getTotalAsset(), s.getPositionValue(),
                s.getCash(), s.getCashFlow(), s.getNote(), s.getCreatedAt());
    }
}
