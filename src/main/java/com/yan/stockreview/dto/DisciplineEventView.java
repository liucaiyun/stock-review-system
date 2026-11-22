package com.yan.stockreview.dto;

import com.yan.stockreview.entity.DisciplineEvent;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 纪律事件的对外视图：不暴露 JPA 乐观锁 version。 */
public record DisciplineEventView(
        Long id,
        String code,
        String name,
        LocalDate triggerDate,
        Double triggerPrice,
        Double stopLine,
        Double costPrice,
        String status,
        LocalDate resolvedDate,
        Double resolvedPrice,
        Integer daysOpen,
        Double extraLossPct,
        String note,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public static DisciplineEventView of(DisciplineEvent e) {
        if (e == null) {
            return null;
        }
        return new DisciplineEventView(e.getId(), e.getCode(), e.getName(), e.getTriggerDate(),
                e.getTriggerPrice(), e.getStopLine(), e.getCostPrice(), e.getStatus(), e.getResolvedDate(),
                e.getResolvedPrice(), e.getDaysOpen(), e.getExtraLossPct(), e.getNote(),
                e.getCreatedAt(), e.getUpdatedAt());
    }
}
