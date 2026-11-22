package com.yan.stockreview.dto;

import com.yan.stockreview.entity.DailyReview;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 每日复盘的对外视图：不暴露 JPA 乐观锁 version。 */
public record DailyReviewView(
        Long id,
        LocalDate reviewDate,
        String marketBias,
        Integer sentiment,
        String content,
        String indexSnapshot,
        String mistakeTags,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public static DailyReviewView of(DailyReview r) {
        if (r == null) {
            return null;
        }
        return new DailyReviewView(r.getId(), r.getReviewDate(), r.getMarketBias(), r.getSentiment(),
                r.getContent(), r.getIndexSnapshot(), r.getMistakeTags(), r.getCreatedAt(), r.getUpdatedAt());
    }
}
