package com.yan.stockreview.util;

import com.github.benmanes.caffeine.cache.Expiry;
import java.time.Duration;
import java.util.function.Supplier;

/**
 * 按「每次写入时的实时 TTL」过期的 Caffeine 策略。
 *
 * <p>固定 {@code expireAfterWrite} 无法表达「盘中短、盘后长」这种随时段变化的时效，
 * 这里在创建/更新时动态取一次 TTL。
 */
public final class TtlExpiry<K, V> implements Expiry<K, V> {

    private final Supplier<Duration> ttl;

    public TtlExpiry(Supplier<Duration> ttl) {
        this.ttl = ttl;
    }

    @Override
    public long expireAfterCreate(K key, V value, long currentTime) {
        return ttl.get().toNanos();
    }

    @Override
    public long expireAfterUpdate(K key, V value, long currentTime, long currentDuration) {
        return ttl.get().toNanos();
    }

    @Override
    public long expireAfterRead(K key, V value, long currentTime, long currentDuration) {
        return currentDuration;
    }
}
