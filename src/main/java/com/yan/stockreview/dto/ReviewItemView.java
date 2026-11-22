package com.yan.stockreview.dto;

import com.yan.stockreview.entity.ReviewItem;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 复盘个股结论的对外视图：不暴露 JPA 乐观锁 version。 */
public record ReviewItemView(
        Long id,
        Long reviewId,
        String code,
        String name,
        String conclusion,
        String note,
        LocalDate itemDate,
        LocalDateTime createdAt
) {
    public static ReviewItemView of(ReviewItem r) {
        if (r == null) {
            return null;
        }
        return new ReviewItemView(r.getId(), r.getReviewId(), r.getCode(), r.getName(),
                r.getConclusion(), r.getNote(), r.getItemDate(), r.getCreatedAt());
    }
}
