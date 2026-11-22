package com.yan.stockreview.dto;

import com.yan.stockreview.entity.TradePlan;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 交易计划的对外视图：不暴露 JPA 乐观锁 version。 */
public record TradePlanView(
        Long id,
        String code,
        String name,
        LocalDate planDate,
        String reason,
        Double planPrice,
        Double stopPrice,
        Double targetPrice,
        Integer holdDays,
        String status,
        Long buyTradeId,
        LocalDate closedOn,
        String closeNote,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public static TradePlanView of(TradePlan p) {
        if (p == null) {
            return null;
        }
        return new TradePlanView(p.getId(), p.getCode(), p.getName(), p.getPlanDate(), p.getReason(),
                p.getPlanPrice(), p.getStopPrice(), p.getTargetPrice(), p.getHoldDays(), p.getStatus(),
                p.getBuyTradeId(), p.getClosedOn(), p.getCloseNote(), p.getCreatedAt(), p.getUpdatedAt());
    }
}
