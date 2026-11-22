package com.yan.stockreview.dto;

import com.yan.stockreview.entity.TradeRecord;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 成交记录的对外视图：不暴露 JPA 乐观锁 version。 */
public record TradeRecordView(
        Long id,
        LocalDate tradeDate,
        String code,
        String name,
        String direction,
        Double shares,
        Double price,
        Double amount,
        String source,
        String note,
        LocalDateTime createdAt
) {
    public static TradeRecordView of(TradeRecord t) {
        if (t == null) {
            return null;
        }
        return new TradeRecordView(t.getId(), t.getTradeDate(), t.getCode(), t.getName(), t.getDirection(),
                t.getShares(), t.getPrice(), t.getAmount(), t.getSource(), t.getNote(), t.getCreatedAt());
    }
}
