package com.yan.stockreview.dto;

import com.yan.stockreview.entity.WatchStock;
import java.time.LocalDateTime;

/** 自选/持仓的对外视图：与实体字段一致，但不暴露 JPA 乐观锁 version 等内部字段。 */
public record WatchStockView(
        Long id,
        String code,
        String name,
        String market,
        String secid,
        String notes,
        Double shares,
        Double costPrice,
        Double costAmount,
        Double stopPct,
        String assetType,
        Integer sortOrder,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public static WatchStockView of(WatchStock s) {
        if (s == null) {
            return null;
        }
        return new WatchStockView(s.getId(), s.getCode(), s.getName(), s.getMarket(), s.getSecid(),
                s.getNotes(), s.getShares(), s.getCostPrice(), s.getCostAmount(), s.getStopPct(),
                s.getAssetType(), s.getSortOrder(), s.getCreatedAt(), s.getUpdatedAt());
    }
}
